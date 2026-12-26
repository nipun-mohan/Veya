"""Veya's Sarvam-only speech and writing gateway."""
import asyncio
import base64
from collections import defaultdict, deque
import html
import hashlib
import hmac
import json
import math
import os
import subprocess
import tempfile
import time
from contextlib import asynccontextmanager
from pathlib import Path

import httpx
import websockets
import firebase_admin
from firebase_admin import auth as firebase_auth
from dotenv import load_dotenv
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, JSONResponse
from pydantic import BaseModel, Field
from server.costs import CloudBillingCosts
from server.dashboard import DASHBOARD_HTML, GatewayMetrics, SUBSCRIPTIONS
from server.privacy import DELETE_ACCOUNT_HTML, PRIVACY_POLICY_HTML, TERMS_OF_SERVICE_HTML
from server.subscriptions import (
    SubscriptionStore, create_razorpay_subscription, fetch_razorpay_subscription,
    fetch_google_play_subscription, GooglePlayPurchaseExpired, razorpay_configuration, verify_razorpay_checkout,
    verify_razorpay_webhook,
)
from server.minimoth import send_otp as minimoth_send_otp, verify_otp as minimoth_verify_otp

load_dotenv(Path(__file__).with_name('.env'))

last_process_duration_ms: int | None = None
last_process_breakdown_ms: dict[str, int] = {}


class SlidingWindowRateLimiter:
    """Small, dependency-free limiter for a single Cloud Run instance.

    Cloud Armor remains the perimeter control for a multi-instance service,
    but this protects provider spend and OTP delivery when a request reaches
    the application.
    """

    def __init__(self) -> None:
        self._requests: dict[str, deque[float]] = defaultdict(deque)
        self._lock = asyncio.Lock()

    async def retry_after(self, key: str, limit: int, window_seconds: int) -> int:
        now = time.monotonic()
        async with self._lock:
            entries = self._requests[key]
            cutoff = now - window_seconds
            while entries and entries[0] <= cutoff:
                entries.popleft()
            if len(entries) >= limit:
                return max(1, math.ceil(entries[0] + window_seconds - now))
            entries.append(now)
            return 0


rate_limiter = SlidingWindowRateLimiter()


def _rate_key(value: str) -> str:
    """Avoid retaining raw phone numbers or UIDs in limiter memory."""
    return hashlib.sha256(value.encode('utf-8')).hexdigest()


async def enforce_rate_limit(key: str, limit: int, window_seconds: int, message: str) -> None:
    retry_after = await rate_limiter.retry_after(key, limit, window_seconds)
    if retry_after:
        raise HTTPException(429, message, headers={'Retry-After': str(retry_after)})


async def enforce_otp_rate_limit(request: Request, phone: str, action: str) -> None:
    forwarded = request.headers.get('x-forwarded-for', '')
    client = forwarded.split(',', 1)[0].strip() or (request.client.host if request.client else 'unknown')
    # Phone limits stop repeated messages to one number; IP limits bound broad
    # enumeration attempts. Both values are hashed before they enter memory.
    await enforce_rate_limit(f'otp-phone:{action}:{_rate_key(phone)}', 4, 15 * 60, 'Too many code requests. Please try again later.')
    await enforce_rate_limit(f'otp-ip:{action}:{_rate_key(client)}', 15, 15 * 60, 'Too many code requests. Please try again later.')


async def enforce_processing_rate_limit(uid: str, operation: str) -> None:
    # Tone exploration involves multiple requests for one message. Keep a
    # generous safeguard without treating normal editing like OTP traffic.
    limit = 180 if operation == 'styles' else 120 if operation in {'translate', 'transcribe', 'audio', 'stream'} else 24
    await enforce_rate_limit(
        f'processing:{operation}:{_rate_key(uid)}', limit, 15 * 60,
        'Veya is temporarily busy. Please try again shortly.',
    )


async def require_premium(store: SubscriptionStore, identity: dict[str, object]) -> dict:
    """Validate Play entitlement at request time; fail closed if unavailable."""
    uid = str(identity['uid'])
    try:
        # This fixed reviewer account is the only subscription exception. The
        # UID comes from a verified Firebase ID token, not from request input.
        if TEST_OTP_PHONE == '+919999999999' and TEST_OTP_CODE:
            phone = str(identity.get('phone_number') or '')
            if not phone:
                try:
                    user = await asyncio.to_thread(firebase_auth.get_user, uid)
                    phone = user.phone_number or ''
                except firebase_auth.UserNotFoundError:
                    phone = ''
            if hmac.compare_digest(phone, TEST_OTP_PHONE):
                return {'status': 'active', 'provider': 'test', 'plan': 'test', 'enforcement_enabled': True}
        credentials = await asyncio.to_thread(store.google_play_credentials_for, uid)
        if not credentials:
            raise HTTPException(402, 'Veya Premium is required. Open Veya to subscribe or restore your purchase.')
        unavailable = False
        for product_id, purchase_token in credentials:
            try:
                payload = await fetch_google_play_subscription(product_id, purchase_token)
                await asyncio.to_thread(store.record_google_play_status, uid, product_id, purchase_token, payload)
                status = await asyncio.to_thread(store.entitlement_for, uid, str(identity.get('phone_number') or '') or None)
                if status.get('status') == 'active':
                    return status
            except GooglePlayPurchaseExpired:
                continue
            except Exception as error:
                print(f'Play entitlement lookup failed: {type(error).__name__}', flush=True)
                unavailable = True
        if unavailable:
            raise HTTPException(503, 'Veya could not verify your subscription. Please check your connection and try again.')
        raise HTTPException(402, 'Your Veya Premium subscription is not active. Open Veya to manage or restore your purchase.')
    except HTTPException:
        raise
    except Exception as error:
        print(f'Premium verification unavailable: {type(error).__name__}', flush=True)
        raise HTTPException(503, 'Veya could not verify your subscription. Please check your connection and try again.')
# Secret-manager values can include a terminal newline. Header values cannot.
SARVAM_API_KEY = os.environ.get('SARVAM_API_KEY', '').strip()
SARVAM_STT_MODEL = os.environ.get('SARVAM_STT_MODEL', 'saaras:v4')
SARVAM_STYLE_MODEL = os.environ.get(
    'SARVAM_STYLE_MODEL', 'sarvam-105b-conversations',
)
SARVAM_BASE_URL = 'https://api.sarvam.ai'
# Required for the internal dashboard. Leave unset to keep the dashboard
# completely unavailable until its value is supplied through Secret Manager.
VEYA_ADMIN_TOKEN = os.environ.get('VEYA_ADMIN_TOKEN', '').strip()

# A single fixed test identity can exercise the complete custom-token login
# flow without sending a real WhatsApp or SMS message.  Both values must be
# configured explicitly in the deployment environment; leaving either blank
# disables this path entirely.  Do not use a customer phone number here.
TEST_OTP_PHONE = os.environ.get('VEYA_TEST_OTP_PHONE', '').strip()
TEST_OTP_CODE = os.environ.get('VEYA_TEST_OTP_CODE', '').strip()
TEST_OTP_REQUEST_ID = 'veya-local-test-otp'

# Languages available in Veya's current selector.
LANGUAGE_NAMES = {
    'as-IN': 'Assamese', 'bn-IN': 'Bengali', 'en-IN': 'English',
    'gu-IN': 'Gujarati', 'hi-IN': 'Hindi', 'kn-IN': 'Kannada',
    'ml-IN': 'Malayalam', 'mr-IN': 'Marathi', 'ne-IN': 'Nepali',
    'pa-IN': 'Punjabi', 'ta-IN': 'Tamil', 'te-IN': 'Telugu',
    'ur-IN': 'Urdu',
}

# Mayura's colloquial mode is available for this subset. For the other
# selector languages, Veya returns the fast formal translation first and
# replaces Casual in the background when style generation completes.
MAYURA_COLLOQUIAL_LANGUAGES = {
    'bn-IN', 'gu-IN', 'hi-IN', 'kn-IN', 'ml-IN', 'mr-IN', 'pa-IN',
    'ta-IN', 'te-IN',
}

# Unicode blocks used to verify that the selected Indic language is returned
# in its native writing system, rather than as a Latin transliteration.
NATIVE_SCRIPT_RANGES = {
    'as-IN': ((0x0980, 0x09FF),),
    'bn-IN': ((0x0980, 0x09FF),),
    'gu-IN': ((0x0A80, 0x0AFF),),
    'hi-IN': ((0x0900, 0x097F),),
    'kn-IN': ((0x0C80, 0x0CFF),),
    'ml-IN': ((0x0D00, 0x0D7F),),
    'mr-IN': ((0x0900, 0x097F),),
    'ne-IN': ((0x0900, 0x097F),),
    'pa-IN': ((0x0A00, 0x0A7F),),
    'ta-IN': ((0x0B80, 0x0BFF),),
    'te-IN': ((0x0C00, 0x0C7F),),
    'ur-IN': ((0x0600, 0x06FF),),
}
TRANSLITERATION_LANGUAGES = {
    'bn-IN', 'gu-IN', 'hi-IN', 'kn-IN', 'ml-IN', 'mr-IN', 'pa-IN',
    'ta-IN', 'te-IN',
}


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.sarvam_client = httpx.AsyncClient(
        timeout=httpx.Timeout(70, connect=10),
        limits=httpx.Limits(max_connections=24, max_keepalive_connections=12),
    )
    app.state.metrics = GatewayMetrics()
    app.state.cloud_costs = CloudBillingCosts()
    app.state.subscriptions = SubscriptionStore()
    yield
    await app.state.sarvam_client.aclose()


app = FastAPI(title='Veya Translation Gateway', lifespan=lifespan)


def require_admin(request: Request) -> None:
    """Keep the operations dashboard separate from mobile Firebase users."""
    supplied = request.headers.get('x-veya-admin-token', '')
    if not VEYA_ADMIN_TOKEN or not hmac.compare_digest(supplied, VEYA_ADMIN_TOKEN):
        raise HTTPException(401, 'Administrator authentication is required.')


def verified_firebase_user(request: Request) -> dict[str, object]:
    header = request.headers.get('authorization', '')
    if not header.startswith('Bearer '):
        raise HTTPException(401, 'Authentication is required.')
    token = header.removeprefix('Bearer ').strip()
    if not token:
        raise HTTPException(401, 'Authentication is required.')
    try:
        if not firebase_admin._apps:
            firebase_admin.initialize_app()
        return firebase_auth.verify_id_token(token, check_revoked=True)
    except Exception as error:
        print(f'Firebase token rejected: {error!r}', flush=True)
        raise HTTPException(401, 'Your session has expired. Please verify your number again.')


def verified_firebase_socket(websocket: WebSocket) -> dict[str, object]:
    """Authenticate the mobile relay without exposing the Sarvam key."""
    header = websocket.headers.get('authorization', '')
    if not header.startswith('Bearer '):
        raise HTTPException(401, 'Authentication is required.')
    token = header.removeprefix('Bearer ').strip()
    try:
        if not firebase_admin._apps:
            firebase_admin.initialize_app()
        return firebase_auth.verify_id_token(token, check_revoked=True)
    except Exception as error:
        print(f'Firebase streaming token rejected: {error!r}', flush=True)
        raise HTTPException(401, 'Your session has expired. Please verify your number again.')


class OtpSendRequest(BaseModel):
    phone: str = Field(pattern=r'^\+[1-9]\d{7,14}$')


class OtpVerifyRequest(OtpSendRequest):
    code: str = Field(pattern=r'^\d{6}$')


def is_test_otp_phone(phone: str) -> bool:
    """Return true only when the explicitly configured test identity matches."""
    return bool(TEST_OTP_PHONE and TEST_OTP_CODE and hmac.compare_digest(phone, TEST_OTP_PHONE))


def firebase_user_for_verified_phone(phone: str) -> str:
    """Use the old Firebase phone user when it exists, preserving app data."""
    if not firebase_admin._apps:
        firebase_admin.initialize_app()
    try:
        return firebase_auth.get_user_by_phone_number(phone).uid
    except firebase_auth.UserNotFoundError:
        # Firebase phone auth uses this phone format as the durable identity.
        # The custom token is issued only after MiniMoth has verified control.
        return firebase_auth.create_user(phone_number=phone).uid


@app.post('/v1/auth/otp/send')
async def send_phone_otp(body: OtpSendRequest, request: Request):
    """Start MiniMoth WhatsApp-first OTP delivery without exposing its key."""
    await enforce_otp_rate_limit(request, body.phone, 'send')
    if is_test_otp_phone(body.phone):
        # Keep the client flow identical to a real delivery, while never
        # contacting MiniMoth for this non-customer test identity.
        return {'otp_id': TEST_OTP_REQUEST_ID, 'expires_at': None}
    try:
        result = await minimoth_send_otp(request.app.state.sarvam_client, body.phone)
        return {
            'otp_id': result.get('otp_id'),
            'expires_at': result.get('expires_at'),
        }
    except ValueError as error:
        # MiniMoth supplies stable public error codes such as OTP_RATE_LIMITED.
        message = str(error)
        status = 429 if message in {'OTP_RATE_LIMITED', 'VERIFY_RATE_LIMITED'} else 400
        raise HTTPException(status, message)
    except RuntimeError as error:
        print(f'MiniMoth send unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Verification is temporarily unavailable.')


@app.post('/v1/auth/otp/verify')
async def verify_phone_otp(body: OtpVerifyRequest, request: Request):
    """Verify with MiniMoth then issue Firebase custom auth for Veya services."""
    try:
        await enforce_otp_rate_limit(request, body.phone, 'verify')
        if is_test_otp_phone(body.phone):
            if not hmac.compare_digest(body.code, TEST_OTP_CODE):
                raise ValueError('OTP_INVALID')
            result = {'identity_id': 'veya-test-identity'}
        else:
            result = await minimoth_verify_otp(
                request.app.state.sarvam_client, body.phone, body.code,
            )
        uid = firebase_user_for_verified_phone(body.phone)
        custom_token = firebase_auth.create_custom_token(uid).decode('utf-8')
        return {'firebase_custom_token': custom_token, 'identity_id': result.get('identity_id')}
    except ValueError as error:
        message = str(error)
        status = 429 if message == 'VERIFY_RATE_LIMITED' else 400
        raise HTTPException(status, message)
    except RuntimeError as error:
        print(f'MiniMoth verification unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Verification is temporarily unavailable.')


@app.get('/v1/subscription')
async def subscription_status(request: Request):
    """Return a freshly verified Play entitlement when one is registered."""
    identity = verified_firebase_user(request)
    uid = str(identity['uid'])
    phone = identity.get('phone_number')
    try:
        store = request.app.state.subscriptions
        try:
            return await require_premium(store, identity)
        except HTTPException as error:
            if error.status_code != 402:
                raise
            status = await asyncio.to_thread(store.entitlement_for, uid, str(phone) if phone else None)
            status['status'] = 'expired'
            return status
    except HTTPException:
        raise
    except Exception as error:
        print(f'Subscription store unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Subscription service is temporarily unavailable.')


@app.get('/v1/subscription/payment-configuration')
async def subscription_payment_configuration(request: Request):
    """Return safe Razorpay readiness metadata; the API secret stays server-only."""
    verified_firebase_user(request)
    return razorpay_configuration()


@app.post('/v1/subscription/checkout')
async def subscription_checkout(request: Request):
    """Create a Razorpay subscription for the signed-in user."""
    identity = verified_firebase_user(request)
    uid = str(identity['uid'])
    await enforce_processing_rate_limit(uid, 'subscription-checkout')
    try:
        checkout = await create_razorpay_subscription(
            uid, str(identity.get('phone_number') or '') or None,
            str(identity.get('email') or '') or None,
        )
        request.app.state.subscriptions.record_checkout(uid, checkout['subscription_id'])
        return checkout
    except RuntimeError as error:
        print(f'Razorpay checkout unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Payment service is temporarily unavailable.')


@app.post('/v1/subscription/verify')
async def subscription_verify(request: Request):
    """Verify Razorpay Checkout's signed subscription result before recording it."""
    identity = verified_firebase_user(request)
    uid = str(identity['uid'])
    try:
        body = await request.json()
        subscription_id = str(body.get('subscription_id') or '')
        payment_id = str(body.get('payment_id') or '')
        signature = str(body.get('signature') or '')
        if not subscription_id or not payment_id or not signature:
            raise HTTPException(400, 'The Razorpay payment response is incomplete.')
        if not request.app.state.subscriptions.owns_subscription(uid, subscription_id):
            raise HTTPException(403, 'This subscription does not belong to the current user.')
        if not verify_razorpay_checkout(subscription_id, payment_id, signature):
            raise HTTPException(400, 'The payment signature is invalid.')
        payload = await fetch_razorpay_subscription(subscription_id)
        request.app.state.subscriptions.record_razorpay_status(uid, payload)
        return request.app.state.subscriptions.entitlement_for(uid, str(identity.get('phone_number') or '') or None)
    except HTTPException:
        raise
    except RuntimeError as error:
        print(f'Razorpay subscription verification unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Payment verification is temporarily unavailable.')


@app.post('/v1/subscription/google-play/verify')
async def verify_google_play_subscription(request: Request):
    """Validate a Play purchase token before granting a Premium entitlement."""
    identity = verified_firebase_user(request)
    uid = str(identity['uid'])
    try:
        body = await request.json()
        product_id = str(body.get('product_id') or '')
        purchase_token = str(body.get('purchase_token') or '')
        if not product_id or not purchase_token or len(purchase_token) > 4096:
            raise HTTPException(400, 'The Google Play purchase is incomplete.')
        payload = await fetch_google_play_subscription(product_id, purchase_token)
        request.app.state.subscriptions.record_google_play_status(
            uid, product_id, purchase_token, payload,
        )
        return request.app.state.subscriptions.entitlement_for(
            uid, str(identity.get('phone_number') or '') or None,
        )
    except HTTPException:
        raise
    except ValueError as error:
        raise HTTPException(400, str(error))
    except RuntimeError as error:
        print(f'Google Play purchase verification unavailable: {error!r}', flush=True)
        raise HTTPException(503, 'Google Play could not verify this subscription.')
    except GooglePlayPurchaseExpired:
        raise HTTPException(400, 'This Google Play purchase has expired.')
    except Exception as error:
        print(f'Google Play purchase verification failed: {type(error).__name__}', flush=True)
        raise HTTPException(503, 'Google Play could not verify this subscription.')


@app.post('/v1/subscription/razorpay/webhook', include_in_schema=False)
async def razorpay_subscription_webhook(request: Request):
    """Accept only signed Razorpay subscription webhooks using the raw body."""
    raw_body = await request.body()
    if not verify_razorpay_webhook(raw_body, request.headers.get('x-razorpay-signature', '')):
        raise HTTPException(401, 'Invalid Razorpay webhook signature.')
    try:
        event = json.loads(raw_body)
        subscription = ((event.get('payload') or {}).get('subscription') or {}).get('entity') or {}
        subscription_id = str(subscription.get('id') or '')
        uid = str((subscription.get('notes') or {}).get('uid') or '')
        if not uid and subscription_id:
            uid = request.app.state.subscriptions.uid_for_subscription(subscription_id) or ''
        if subscription_id and uid:
            request.app.state.subscriptions.record_razorpay_status(
                uid, subscription, request.headers.get('x-razorpay-event-id'),
            )
    except (TypeError, ValueError) as error:
        print(f'Invalid Razorpay webhook payload: {error!r}', flush=True)
        raise HTTPException(400, 'Invalid webhook payload.')
    return {'ok': True}


class TranslateRequest(BaseModel):
    """Compatibility payload used by the currently installed Android build."""

    text: str = Field(min_length=1, max_length=6000)
    source_language: str
    target_language: str = 'en-IN'
    styles: list[str] = ['casual', 'formal']


class DeferredStylesRequest(BaseModel):
    original_text: str = Field(min_length=1, max_length=6000)
    english_text: str = ''
    source_language: str
    tone: str | None = None


TONE_INSTRUCTIONS = {
    'professional': 'Use clear, respectful workplace language.',
    'casual': 'Use relaxed, natural everyday language.',
    'friendly': 'Use warm, approachable language.',
    'short': 'Be concise while retaining the important meaning.',
    'empathetic': 'Use sensitive, supportive, thoughtful language.',
    'sarcastic': 'Use a lightly sarcastic tone without adding new claims.',
    'gen-z': 'Use contemporary, natural Gen-Z phrasing without forced slang.',
    'angry': 'Express frustration firmly without threats, abuse, or invented facts.',
    'rewrite': 'Improve clarity and grammar while retaining the original tone.',
}


class AudioDurationLimitExceeded(Exception):
    """Saaras' synchronous endpoint accepts at most 30 seconds of audio."""


def ensure_sarvam() -> None:
    if not SARVAM_API_KEY:
        raise HTTPException(503, 'SARVAM_API_KEY is not configured on the gateway.')


def ensure_language(language: str) -> str:
    if language not in LANGUAGE_NAMES:
        raise HTTPException(400, 'This speaking language is not supported by Saaras.')
    return language


def sarvam_headers() -> dict[str, str]:
    return {'api-subscription-key': SARVAM_API_KEY}


def gateway_error(product: str, response: httpx.Response) -> HTTPException:
    print(f'{product} failed: {response.status_code} {response.text[:500]}', flush=True)
    if response.status_code == 429:
        return HTTPException(429, f'{product} is busy. Please try again shortly.')
    return HTTPException(502, f'{product} failed ({response.status_code}).')


async def saaras_transcribe(
    client: httpx.AsyncClient, audio: bytes, source_language: str,
    filename: str | None, content_type: str | None,
) -> tuple[str, str]:
    # The language chosen in Veya is the desired output language. A recording
    # can still be spoken in another language, so let Saaras identify it first.
    ensure_language(source_language)
    # When Veya is set to English, use Saaras' audio-to-English mode. It
    # translates the speech before any Roman Indic transcript can be emitted,
    # which is more reliable than trying to identify a Latin-script result.
    mode = 'translate' if source_language == 'en-IN' else 'transcribe'
    response = await client.post(
        f'{SARVAM_BASE_URL}/speech-to-text',
        headers=sarvam_headers(),
        data={'model': SARVAM_STT_MODEL, 'mode': mode, 'language_code': 'unknown'},
        files={'file': (Path(filename or 'recording.m4a').name, audio, content_type or 'audio/mp4')},
    )
    if response.status_code >= 300:
        if (
            response.status_code == 400
            and 'maximum limit of 30 seconds' in response.text
        ):
            raise AudioDurationLimitExceeded
        raise gateway_error('Saaras transcription', response)
    try:
        payload = response.json()
        return (
            str(payload['transcript']).strip(),
            str(payload.get('language_code') or 'auto').strip(),
        )
    except (KeyError, TypeError, ValueError):
        raise HTTPException(502, 'Saaras returned an invalid transcription response.')


def split_audio_into_saaras_segments(source: Path, output_dir: Path) -> list[Path]:
    """Transcode into 28-second M4A segments, below Saaras' 30s ceiling."""
    pattern = output_dir / 'segment-%03d.m4a'
    subprocess.run(
        [
            'ffmpeg', '-hide_banner', '-loglevel', 'error', '-y', '-i', str(source),
            '-f', 'segment', '-segment_time', '28', '-c:a', 'aac', '-b:a', '24k',
            str(pattern),
        ],
        check=True,
        timeout=45,
    )
    return sorted(output_dir.glob('segment-*.m4a'))


async def transcribe_recording(
    client: httpx.AsyncClient, audio: bytes, source_language: str,
    filename: str | None, content_type: str | None,
) -> tuple[str, str]:
    """Use the fast direct path, splitting only recordings over 30 seconds."""
    try:
        return await saaras_transcribe(
            client, audio, source_language, filename, content_type,
        )
    except AudioDurationLimitExceeded:
        print('Veya: splitting recording longer than Saaras synchronous limit', flush=True)
        with tempfile.TemporaryDirectory(prefix='veya-audio-') as directory:
            work = Path(directory)
            source = work / 'recording.m4a'
            source.write_bytes(audio)
            try:
                segments = await asyncio.to_thread(
                    split_audio_into_saaras_segments, source, work,
                )
            except (OSError, subprocess.SubprocessError) as error:
                print(f'Veya audio segmentation failed: {error!r}', flush=True)
                raise HTTPException(502, 'Could not prepare the long recording.')
            if not segments:
                raise HTTPException(502, 'Could not split the long recording.')
            transcripts = []
            detected_languages = []
            for segment in segments:
                text, detected_language = await saaras_transcribe(
                    client, segment.read_bytes(), source_language,
                    segment.name, 'audio/mp4',
                )
                if text:
                    transcripts.append(text)
                    detected_languages.append(detected_language)
            detected_language = (
                detected_languages[0]
                if detected_languages and len(set(detected_languages)) == 1
                else 'auto'
            )
            return ' '.join(transcripts).strip(), detected_language


def translation_source_language(language: str) -> str:
    """Allow the provider to detect mixed or unrecognised STT output."""
    if language == 'auto' or language in LANGUAGE_NAMES:
        return language
    if language.lower().startswith('en'):
        return 'en-IN'
    return 'auto'


async def sarvam_translate(
    client: httpx.AsyncClient, text: str, source_language: str,
    target_language: str = 'en-IN',
) -> str:
    language = translation_source_language(source_language)
    target = ensure_language(target_language)
    if language == target:
        return text.strip()
    response = await client.post(
        f'{SARVAM_BASE_URL}/translate',
        headers={**sarvam_headers(), 'Content-Type': 'application/json'},
        json={
            'input': text,
            'source_language_code': language,
            'target_language_code': target,
            'model': 'sarvam-translate:v1',
            'mode': 'formal',
        },
    )
    if response.status_code >= 300:
        raise gateway_error('Sarvam translation', response)
    try:
        translated = str(response.json()['translated_text']).strip()
        # Translate is billed by input characters. Count only successful calls.
        app.state.metrics.record_sarvam_translation(len(text))
        return translated
    except (KeyError, TypeError, ValueError):
        raise HTTPException(502, 'Sarvam returned an invalid translation response.')


async def normalize_transcript(
    client: httpx.AsyncClient, transcript: str, detected_language: str,
    selected_language: str,
) -> str:
    """Convert speech into the selected language's normal native script."""
    source = translation_source_language(detected_language)
    normalized = transcript if source == selected_language else await sarvam_translate(
        client, transcript, source, selected_language,
    )
    if not needs_native_script(normalized, selected_language):
        return normalized
    if selected_language in TRANSLITERATION_LANGUAGES:
        return await sarvam_transliterate_to_native(client, normalized, selected_language)
    # The transliteration endpoint does not cover every Veya language. The
    # translation model supports them all and returns their native script.
    return await sarvam_translate(client, normalized, 'auto', selected_language)


def needs_native_script(text: str, language: str) -> bool:
    ranges = NATIVE_SCRIPT_RANGES.get(language)
    letters = [char for char in text if char.isalpha()]
    if not ranges or not letters:
        return False
    native_letters = sum(
        any(start <= ord(char) <= end for start, end in ranges)
        for char in letters
    )
    # Do not accept a romanized sentence merely because it contains one native
    # character. Code-mixed output still passes when the selected script is the
    # dominant script, while Latin-dominant output is converted.
    return native_letters / len(letters) < 0.60


async def sarvam_transliterate_to_native(
    client: httpx.AsyncClient, text: str, target_language: str,
) -> str:
    response = await client.post(
        f'{SARVAM_BASE_URL}/transliterate',
        headers={**sarvam_headers(), 'Content-Type': 'application/json'},
        json={
            'input': text,
            'source_language_code': 'en-IN',
            'target_language_code': target_language,
            'numerals_format': 'international',
        },
    )
    if response.status_code >= 300:
        raise gateway_error('Sarvam native-script conversion', response)
    try:
        return str(response.json()['transliterated_text']).strip()
    except (KeyError, TypeError, ValueError):
        raise HTTPException(502, 'Sarvam returned an invalid native-script conversion.')


async def mayura_casual_translate(
    client: httpx.AsyncClient, text: str, source_language: str,
) -> str:
    response = await client.post(
        f'{SARVAM_BASE_URL}/translate',
        headers={**sarvam_headers(), 'Content-Type': 'application/json'},
        json={
            'input': text,
            'source_language_code': source_language,
            'target_language_code': 'en-IN',
            'model': 'mayura:v1',
            'mode': 'modern-colloquial',
        },
    )
    if response.status_code >= 300:
        raise gateway_error('Mayura casual translation', response)
    try:
        return str(response.json()['translated_text']).strip()
    except (KeyError, TypeError, ValueError):
        raise HTTPException(502, 'Mayura returned an invalid casual translation response.')


def split_text_for_mayura(text: str, limit: int = 900) -> list[str]:
    """Keep each Mayura request below its 1,000-character input limit."""
    words = text.split()
    if not words:
        return []
    chunks: list[str] = []
    current: list[str] = []
    current_length = 0
    for word in words:
        proposed = current_length + len(word) + (1 if current else 0)
        if current and proposed > limit:
            chunks.append(' '.join(current))
            current = [word]
            current_length = len(word)
        else:
            current.append(word)
            current_length = proposed
    if current:
        chunks.append(' '.join(current))
    return chunks


async def mayura_casual_translate_long(
    client: httpx.AsyncClient, text: str, source_language: str,
) -> str:
    chunks = split_text_for_mayura(text)
    if len(chunks) == 1:
        return await mayura_casual_translate(client, chunks[0], source_language)
    translated = await asyncio.gather(*[
        mayura_casual_translate(client, chunk, source_language) for chunk in chunks
    ])
    return ' '.join(part.strip() for part in translated if part.strip())


async def sarvam_deferred_styles(
    client: httpx.AsyncClient, original: str, english: str, source_language: str,
) -> dict[str, str]:
    # The initial result only needs Casual. Translate here so the foreground
    # response does not wait for a second provider call.
    if not english:
        english = await sarvam_translate(client, original, source_language)
    prompt = (
        'Return JSON only with exactly two non-empty string keys: casual and formal. '
        f'The English meaning of the user message is: {english!r}. '
        'Both values MUST preserve the exact meaning, names, numbers, and intent. '
        'Do not add facts, labels, explanations, or sign-offs. '
        'casual: rewrite as a warm, natural chat message. Use at most two small, context-appropriate emojis only when they improve a clearly friendly or informal message. Never add emojis to sensitive, urgent, financial, medical, legal, apologetic, or serious messages. '
        'formal: rewrite as polished, professional, respectful English with complete sentences. Do not use emojis, slang, contractions, or casual filler.'
    )
    response = await client.post(
        f'{SARVAM_BASE_URL}/v1/chat/completions',
        headers={**sarvam_headers(), 'Content-Type': 'application/json'},
        json={
            'model': SARVAM_STYLE_MODEL,
            'messages': [{'role': 'user', 'content': prompt}],
            'temperature': 0.2,
            'max_tokens': 350,
            'response_format': {'type': 'json_object'},
        },
    )
    if response.status_code >= 300:
        raise gateway_error('Sarvam deferred style generation', response)
    try:
        values = json.loads(response.json()['choices'][0]['message']['content'])
        styles = {
            'casual': str(values['casual']).strip(),
            'formal': str(values['formal']).strip(),
        }
        if not all(styles.values()):
            raise ValueError('empty style output')
        app.state.metrics.record_sarvam_style(prompt, f"{styles['casual']}\n{styles['formal']}")
        return styles
    except (KeyError, IndexError, TypeError, ValueError, json.JSONDecodeError) as error:
        print(f'Veya deferred styles parsing failed: {error!r}', flush=True)
        raise HTTPException(502, 'Sarvam returned invalid deferred styles.')


async def sarvam_tone(client: httpx.AsyncClient, english: str, tone: str) -> str:
    instruction = TONE_INSTRUCTIONS.get(tone)
    if instruction is None:
        raise HTTPException(400, 'This tone is not supported.')
    prompt = (
        'Return JSON only with one non-empty string field named text. '
        'Rewrite the supplied message in the requested style. Preserve its meaning, '
        'names, numbers and intent. Do not add facts, explanations or labels. '
        f'Style: {instruction}\nMessage: {json.dumps(english, ensure_ascii=False)}'
    )
    response = await client.post(
        f'{SARVAM_BASE_URL}/v1/chat/completions',
        headers={**sarvam_headers(), 'Content-Type': 'application/json'},
        json={'model': SARVAM_STYLE_MODEL, 'messages': [{'role': 'user', 'content': prompt}],
              'temperature': 0.2, 'max_tokens': 350, 'response_format': {'type': 'json_object'}},
    )
    if response.status_code >= 300:
        raise gateway_error('Sarvam tone generation', response)
    try:
        result = json.loads(response.json()['choices'][0]['message']['content'])['text']
        if not isinstance(result, str) or not result.strip():
            raise ValueError('empty tone output')
        app.state.metrics.record_sarvam_style(prompt, result)
        return result.strip()
    except (KeyError, IndexError, TypeError, ValueError, json.JSONDecodeError):
        raise HTTPException(502, 'Sarvam returned an invalid tone response.')


async def create_response(client: httpx.AsyncClient, transcript: str, source_language: str) -> dict[str, object]:
    # Produce both visible styles inside the authenticated recording request.
    # A separate mobile /styles call is rejected by the edge WAF on some
    # networks, which left the two tabs showing the same initial translation.
    english = transcript if source_language == 'en-IN' else await sarvam_translate(
        client, transcript, source_language,
    )
    styles = await sarvam_deferred_styles(client, transcript, english, source_language)
    return {
        'original_text': transcript,
        'english_text': english,
        'styles': styles,
    }


@app.middleware('http')
async def measure_process_time(request, call_next):
    global last_process_duration_ms
    started = time.perf_counter()
    try:
        response = await call_next(request)
    except Exception:
        request.app.state.metrics.record_http(request.url.path, 500)
        raise
    if request.url.path not in {'/health', '/internal/dashboard', '/internal/api/overview'}:
        request.app.state.metrics.record_http(request.url.path, response.status_code)
    if request.url.path in {'/process', '/process-audio'}:
        last_process_duration_ms = round((time.perf_counter() - started) * 1000)
        response.headers['X-Veya-Process-Ms'] = str(last_process_duration_ms)
        print(f'Veya {request.url.path}: {last_process_duration_ms}ms', flush=True)
    return response


@app.get('/health')
def health():
    # This endpoint is public for uptime checks. Keep provider and deployment
    # metadata behind the authenticated internal dashboard.
    return {'ok': True}


@app.get('/privacy', response_class=HTMLResponse, include_in_schema=False)
def privacy_policy():
    """Public, stable privacy-policy URL for the app and Play Console."""
    return PRIVACY_POLICY_HTML


@app.get('/terms', response_class=HTMLResponse, include_in_schema=False)
def terms_of_service():
    """Public, stable terms-of-service URL for Veya and Play Console."""
    return TERMS_OF_SERVICE_HTML


@app.get('/delete-account', response_class=HTMLResponse, include_in_schema=False)
def delete_account():
    """Public account-deletion instructions required for the Play listing."""
    return DELETE_ACCOUNT_HTML


@app.get('/.well-known/assetlinks.json', include_in_schema=False)
def android_asset_links():
    """Authorize Veya to receive the optional subscription return link."""
    return JSONResponse([{
        'relation': ['delegate_permission/common.handle_all_urls'],
        'target': {
            'namespace': 'android_app',
            'package_name': 'app.veya.veya',
            'sha256_cert_fingerprints': [
                '98:7C:6D:22:CF:8E:FB:5D:D9:91:07:03:96:EB:7E:66:74:D8:A6:BE:F8:74:16:F2:BA:6B:8E:19:6D:BD:68:84',
            ],
        },
    }])


@app.get('/subscription/return', response_class=HTMLResponse, include_in_schema=False)
def subscription_return(request: Request):
    """Fallback for browsers that cannot hand the verified return URL to Veya."""
    query = request.url.query
    target = f'veya://subscription/return?{query}' if query else 'veya://subscription/return'
    safe_target = html.escape(target, quote=True)
    return HTMLResponse(
        f'''<!doctype html><html><head><meta name="viewport" content="width=device-width, initial-scale=1" />
        <title>Return to Veya</title></head><body style="font-family:sans-serif;padding:32px">
        <h2>Returning to Veya…</h2><p>If Veya does not open automatically, tap below.</p>
        <p><a href="{safe_target}">Open Veya</a></p><script>location.replace({json.dumps(target)});</script>
        </body></html>''',
    )


@app.get('/internal/dashboard', response_class=HTMLResponse, include_in_schema=False)
def internal_dashboard():
    """The page contains no data; API reads require the admin header."""
    return DASHBOARD_HTML


@app.get('/internal/api/overview', include_in_schema=False)
def internal_overview(request: Request):
    require_admin(request)
    metrics = request.app.state.metrics.snapshot()
    return {
        **metrics,
        'health': health(),
        'cloud_costs': request.app.state.cloud_costs.snapshot(),
        'subscriptions': [
            {'icon': icon, 'name': name, 'purpose': purpose, 'cost_status': status}
            for icon, name, purpose, status in SUBSCRIPTIONS
        ],
    }


@app.post('/translate')
async def translate_compat(payload: TranslateRequest, request: Request):
    """Serve older app builds that translate an already-transcribed string."""
    identity = verified_firebase_user(request)
    await require_premium(request.app.state.subscriptions, identity)
    await enforce_processing_rate_limit(str(identity['uid']), 'translate')
    ensure_sarvam()
    ensure_language(payload.source_language)
    try:
        return await create_response(
            request.app.state.sarvam_client,
            payload.text,
            payload.source_language,
        )
    except httpx.TimeoutException:
        raise HTTPException(504, 'Sarvam processing timed out. Please retry.')
    except httpx.RequestError as error:
        print(f'Sarvam translate connection error: {error!r}', flush=True)
        raise HTTPException(502, 'Cannot reach Sarvam.')


@app.post('/transcribe')
async def transcribe_compat(
    request: Request, file: UploadFile = File(...), source_language: str = Form(...),
):
    """Serve older app builds that upload audio before calling /translate."""
    identity = verified_firebase_user(request)
    await require_premium(request.app.state.subscriptions, identity)
    await enforce_processing_rate_limit(str(identity['uid']), 'transcribe')
    ensure_sarvam()
    ensure_language(source_language)
    try:
        audio = await file.read(20 * 1024 * 1024 + 1)
        if not audio:
            raise HTTPException(400, 'No recording was uploaded.')
        if len(audio) > 20 * 1024 * 1024:
            raise HTTPException(413, 'Recording is too large.')
        transcript, detected_language = await transcribe_recording(
            request.app.state.sarvam_client, audio, source_language,
            file.filename, file.content_type,
        )
        if not transcript:
            raise HTTPException(422, 'No speech was detected. Please try again.')
        normalized = await normalize_transcript(
            request.app.state.sarvam_client, transcript,
            detected_language, source_language,
        )
        return {
            'transcript': normalized,
            'english': await sarvam_translate(
                request.app.state.sarvam_client, normalized, source_language,
            ),
            'detected_language': detected_language,
        }
    except httpx.TimeoutException:
        raise HTTPException(504, 'Saaras transcription timed out. Please retry.')
    except httpx.RequestError as error:
        print(f'Saaras transcription connection error: {error!r}', flush=True)
        raise HTTPException(502, 'Cannot reach Saaras.')
    finally:
        await file.close()


@app.post('/styles')
async def deferred_styles(req: DeferredStylesRequest, request: Request):
    identity = verified_firebase_user(request)
    await require_premium(request.app.state.subscriptions, identity)
    await enforce_processing_rate_limit(str(identity['uid']), 'styles')
    ensure_sarvam()
    ensure_language(req.source_language)
    try:
        if req.tone is not None:
            if req.tone not in TONE_INSTRUCTIONS:
                raise HTTPException(400, 'This tone is not supported.')
            english = req.english_text or await sarvam_translate(
                request.app.state.sarvam_client, req.original_text, req.source_language,
            )
            return {'tone': req.tone, 'text': await sarvam_tone(request.app.state.sarvam_client, english, req.tone)}
        styles = await sarvam_deferred_styles(
            request.app.state.sarvam_client,
            req.original_text,
            req.english_text,
            req.source_language,
        )
        return {'styles': styles}
    except httpx.TimeoutException:
        raise HTTPException(504, 'Style generation timed out. Please retry.')
    except httpx.RequestError as error:
        print(f'Sarvam styles connection error: {error!r}', flush=True)
        raise HTTPException(502, 'Cannot reach Sarvam.')


@app.post('/styles-raw')
async def deferred_styles_raw(request: Request):
    """Accept opaque style payloads without asking the edge WAF to parse text."""
    if request.headers.get('content-type', '').split(';', 1)[0].strip() != 'application/octet-stream':
        raise HTTPException(415, 'Use the Veya style payload format.')
    identity = verified_firebase_user(request)
    await require_premium(request.app.state.subscriptions, identity)
    await enforce_processing_rate_limit(str(identity['uid']), 'styles')
    try:
        encoded = await request.body()
        decoded = base64.urlsafe_b64decode(encoded + b'=' * (-len(encoded) % 4))
        req = DeferredStylesRequest.model_validate_json(decoded)
    except (ValueError, UnicodeDecodeError):
        raise HTTPException(400, 'Invalid style payload.')
    ensure_sarvam()
    ensure_language(req.source_language)
    try:
        if req.tone is not None:
            if req.tone not in TONE_INSTRUCTIONS:
                raise HTTPException(400, 'This tone is not supported.')
            english = req.english_text or await sarvam_translate(
                request.app.state.sarvam_client, req.original_text, req.source_language,
            )
            return {'tone': req.tone, 'text': await sarvam_tone(request.app.state.sarvam_client, english, req.tone)}
        styles = await sarvam_deferred_styles(
            request.app.state.sarvam_client,
            req.original_text,
            req.english_text,
            req.source_language,
        )
        return {'styles': styles}
    except httpx.TimeoutException:
        raise HTTPException(504, 'Style generation timed out. Please retry.')
    except httpx.RequestError as error:
        print(f'Sarvam styles connection error: {error!r}', flush=True)
        raise HTTPException(502, 'Cannot reach Sarvam.')


async def process_audio_bytes(
    request: Request,
    audio: bytes,
    source_language: str,
    filename: str,
    content_type: str,
):
    global last_process_breakdown_ms
    identity = verified_firebase_user(request)
    await require_premium(request.app.state.subscriptions, identity)
    await enforce_processing_rate_limit(str(identity['uid']), 'audio')
    ensure_sarvam()
    ensure_language(source_language)
    try:
        if not audio:
            raise HTTPException(400, 'No recording was uploaded.')
        if len(audio) > 20 * 1024 * 1024:
            raise HTTPException(413, 'Recording is too large.')
        transcription_started = time.perf_counter()
        transcript, detected_language = await transcribe_recording(
            request.app.state.sarvam_client, audio, source_language, filename, content_type,
        )
        transcription_ms = round((time.perf_counter() - transcription_started) * 1000)
        if not transcript:
            raise HTTPException(422, 'No speech was detected. Please try again.')
        response_started = time.perf_counter()
        normalized_transcript = await normalize_transcript(
            request.app.state.sarvam_client, transcript,
            detected_language, source_language,
        )
        result = await create_response(
            request.app.state.sarvam_client, normalized_transcript, source_language,
        )
        response_ms = round((time.perf_counter() - response_started) * 1000)
        last_process_breakdown_ms = {
            'transcription': transcription_ms,
            'initial_translation': response_ms,
        }
        return {**result, 'detected_language': detected_language}
    except httpx.TimeoutException:
        raise HTTPException(504, 'Sarvam processing timed out. Please retry.')
    except httpx.RequestError as error:
        print(f'Saaras processing connection error: {error!r}', flush=True)
        raise HTTPException(502, 'Cannot reach Sarvam.')


@app.post('/process')
async def process(
    request: Request, file: UploadFile = File(...), source_language: str = Form(...),
):
    """Compatibility endpoint for existing multipart clients."""
    audio = await file.read(20 * 1024 * 1024 + 1)
    try:
        return await process_audio_bytes(
            request, audio, source_language, file.filename or 'recording.m4a',
            file.content_type or 'audio/mp4',
        )
    finally:
        await file.close()


@app.post('/process-audio')
async def process_raw_audio(request: Request):
    """Accept a direct M4A body so Cloud Armor never parses binary as form data."""
    source_language = request.headers.get('x-veya-source-language', '')
    if request.headers.get('content-type', '').split(';', 1)[0].strip() != 'audio/mp4':
        raise HTTPException(415, 'Upload an M4A audio recording.')
    # Reject unauthenticated or unsupported requests before accepting their
    # body, keeping the raw-upload path as tightly bounded as the legacy one.
    verified_firebase_user(request)
    ensure_language(source_language)
    audio = await request.body()
    return await process_audio_bytes(
        request, audio, source_language, 'recording.m4a', 'audio/mp4',
    )


@app.websocket('/stream')
async def stream_audio(websocket: WebSocket):
    """Relay raw PCM from Veya to Sarvam's realtime STT WebSocket."""
    await websocket.accept()
    stream_started = False
    stream_outcome = 'failed'
    try:
        identity = verified_firebase_socket(websocket)
        await require_premium(websocket.app.state.subscriptions, identity)
        await enforce_processing_rate_limit(str(identity['uid']), 'stream')
        ensure_sarvam()
        source_language = websocket.query_params.get('source_language', '')
        ensure_language(source_language)
        websocket.app.state.metrics.stream_opened()
        stream_started = True
    except HTTPException as error:
        await websocket.send_json({'type': 'error', 'message': error.detail})
        await websocket.close(code=4402 if error.status_code == 402 else 4401 if error.status_code == 401 else 1011)
        return

    params = {
        'language_code': 'auto', 'model': SARVAM_STT_MODEL,
        'mode': 'transcribe', 'stream_type': 'balanced',
        'endpointing': 'manual', 'encoding': 'linear16', 'sample_rate': '16000',
    }
    query = '&'.join(f'{key}={value}' for key, value in params.items())
    sarvam_url = f'wss://api.sarvam.ai/speech-to-text-realtime/ws?{query}'
    client_finished = asyncio.Event()
    final_parts: list[str] = []
    audio_bytes_sent = 0

    try:
        async with websockets.connect(
            sarvam_url,
            additional_headers=sarvam_headers(),
            open_timeout=12, close_timeout=5, max_size=2 * 1024 * 1024,
        ) as sarvam:
            await websocket.send_json({'type': 'ready'})
            await sarvam.send(json.dumps({'event': 'speech_start'}))

            async def forward_audio() -> None:
                nonlocal stream_outcome, audio_bytes_sent
                while True:
                    message = json.loads(await websocket.receive_text())
                    event = message.get('event')
                    if event == 'audio':
                        audio = message.get('audio', '')
                        if not isinstance(audio, str) or len(audio) > 18000:
                            raise ValueError('Invalid audio frame.')
                        # 16 kHz, 16-bit mono PCM: 32,000 bytes per second.
                        # Base64 padding is excluded from the byte estimate.
                        audio_bytes_sent += len(audio.rstrip('=')) * 3 // 4
                        await sarvam.send(json.dumps({'event': 'audio_input', 'audio': audio}))
                    elif event == 'finish':
                        client_finished.set()
                        await sarvam.send(json.dumps({'event': 'speech_end'}))
                        await sarvam.send(json.dumps({'event': 'flush'}))
                        return
                    elif event == 'cancel':
                        stream_outcome = 'cancelled'
                        return

            async def receive_results() -> None:
                nonlocal stream_outcome
                async for raw in sarvam:
                    data = json.loads(raw)
                    event = data.get('event', '')
                    text = str(data.get('text') or data.get('transcript') or '').strip()
                    if event == 'transcript.partial' and text:
                        await websocket.send_json({'type': 'partial', 'text': text})
                    elif event == 'transcript.final' and text:
                        final_parts.append(text)
                        if client_finished.is_set():
                            transcript = ' '.join(final_parts).strip()
                            detected = str(data.get('language') or source_language)
                            normalized = await normalize_transcript(
                                websocket.app.state.sarvam_client, transcript,
                                detected, source_language,
                            )
                            result = await create_response(
                                websocket.app.state.sarvam_client,
                                normalized, source_language,
                            )
                            await websocket.send_json({
                                'type': 'result', **result,
                                'detected_language': detected,
                            })
                            stream_outcome = 'completed'
                            return
                    elif event == 'error':
                        await websocket.send_json({
                            'type': 'error',
                            'message': str(data.get('message') or 'Sarvam streaming failed.'),
                        })
                        return

            sender = asyncio.create_task(forward_audio())
            receiver = asyncio.create_task(receive_results())
            done, pending = await asyncio.wait(
                {sender, receiver}, return_when=asyncio.FIRST_COMPLETED,
            )
            # Always retrieve task exceptions. In particular, a normal mobile
            # disconnect raises WebSocketDisconnect in forward_audio; leaving
            # it unretrieved could leave the Sarvam relay in an inconsistent
            # state and produce a spurious error on the next recording.
            if sender in done:
                sender.result()
                if not receiver.done():
                    await receiver
            else:
                receiver.result()
            for task in pending:
                task.cancel()
            if pending:
                await asyncio.gather(*pending, return_exceptions=True)
    except (WebSocketDisconnect, asyncio.CancelledError):
        return
    except Exception as error:
        print(f'Sarvam stream failed: {error!r}', flush=True)
        # A mobile client may have already disconnected (for example after a
        # network hand-off), in which case ASGI forbids another send. Android
        # handles that close locally and shows the retry state.
    finally:
        if stream_started:
            websocket.app.state.metrics.stream_finished(stream_outcome)
            websocket.app.state.metrics.record_sarvam_stt(audio_bytes_sent / 32_000)
        try:
            await websocket.close()
        except Exception:
            pass
