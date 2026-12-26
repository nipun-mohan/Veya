import asyncio
import base64
import json
from datetime import UTC, datetime, timedelta
import unittest
from unittest.mock import AsyncMock, MagicMock, patch

from fastapi import HTTPException
from fastapi.testclient import TestClient
from server.app import app, require_premium
from server.subscriptions import _google_play_is_active, GooglePlayPurchaseExpired


class PlayStateTests(unittest.TestCase):
    def test_access_requires_valid_state_and_future_expiry(self):
        now = datetime.now(UTC)
        future = (now + timedelta(days=1)).isoformat()
        past = (now - timedelta(seconds=1)).isoformat()
        for state in ('ACTIVE', 'IN_GRACE_PERIOD', 'CANCELED'):
            self.assertTrue(_google_play_is_active(f'SUBSCRIPTION_STATE_{state}', future, now))
            self.assertFalse(_google_play_is_active(f'SUBSCRIPTION_STATE_{state}', past, now))
        for state in ('ON_HOLD', 'PAUSED', 'EXPIRED', 'PENDING'):
            self.assertFalse(_google_play_is_active(f'SUBSCRIPTION_STATE_{state}', future, now))
        self.assertFalse(_google_play_is_active('SUBSCRIPTION_STATE_ACTIVE', None, now))


class FakeStore:
    def __init__(self, tokens):
        self.tokens = tokens
        self.status = 'expired'

    def google_play_credentials_for(self, uid):
        return self.tokens

    def record_google_play_status(self, uid, product, token, payload):
        self.status = payload['status']

    def entitlement_for(self, uid, phone):
        return {'status': self.status}


class PremiumGateTests(unittest.IsolatedAsyncioTestCase):
    async def test_only_configured_test_identity_is_exempt(self):
        with patch('server.app.TEST_OTP_PHONE', '+919999999999'), patch('server.app.TEST_OTP_CODE', 'configured'):
            result = await require_premium(FakeStore([]), {'uid': 'reviewer', 'phone_number': '+919999999999'})
            self.assertEqual(result['status'], 'active')
            self.assertEqual(result['provider'], 'test')
            with self.assertRaises(HTTPException) as error:
                await require_premium(FakeStore([]), {'uid': 'other', 'phone_number': '+919999999998'})
            self.assertEqual(error.exception.status_code, 402)

    async def test_test_identity_without_phone_claim_uses_firebase_user(self):
        user = MagicMock(phone_number='+919999999999')
        with patch('server.app.TEST_OTP_PHONE', '+919999999999'), patch('server.app.TEST_OTP_CODE', 'configured'), patch('server.app.firebase_auth.get_user', return_value=user):
            result = await require_premium(FakeStore([]), {'uid': 'reviewer'})
            self.assertEqual(result['provider'], 'test')

    async def test_missing_purchase_is_denied(self):
        with self.assertRaises(HTTPException) as error:
            await require_premium(FakeStore([]), {'uid': 'user'})
        self.assertEqual(error.exception.status_code, 402)

    async def test_active_subscription_is_allowed(self):
        with patch('server.app.fetch_google_play_subscription', new=AsyncMock(return_value={'status': 'active'})):
            self.assertEqual((await require_premium(FakeStore([('monthly', 'token')]), {'uid': 'user'}))['status'], 'active')

    async def test_expired_token_does_not_hide_another_active_plan(self):
        lookup = AsyncMock(side_effect=[GooglePlayPurchaseExpired(), {'status': 'active'}])
        with patch('server.app.fetch_google_play_subscription', new=lookup):
            self.assertEqual((await require_premium(FakeStore([('monthly', 'old'), ('yearly', 'new')]), {'uid': 'user'}))['status'], 'active')

    async def test_play_outage_does_not_grant_access(self):
        with patch('server.app.fetch_google_play_subscription', new=AsyncMock(side_effect=RuntimeError('unavailable'))):
            with self.assertRaises(HTTPException) as error:
                await require_premium(FakeStore([('monthly', 'token')]), {'uid': 'user'})
            self.assertEqual(error.exception.status_code, 503)


class ProtectedRouteTests(unittest.TestCase):
    def test_voice_and_style_routes_reject_missing_subscription(self):
        app.state.subscriptions = FakeStore([])
        app.state.metrics = MagicMock()
        with patch('server.app.verified_firebase_user', return_value={'uid': 'user'}):
            client = TestClient(app)
            calls = [
                ('/translate', {'json': {'text': 'hello', 'source_language': 'en-IN'}}),
                ('/styles', {'json': {'original_text': 'hello', 'source_language': 'en-IN'}}),
                ('/styles-raw', {'content': b'anything', 'headers': {'content-type': 'application/octet-stream'}}),
                ('/transcribe', {'files': {'file': ('voice.m4a', b'audio', 'audio/mp4')}, 'data': {'source_language': 'en-IN'}}),
                ('/process', {'files': {'file': ('voice.m4a', b'audio', 'audio/mp4')}, 'data': {'source_language': 'en-IN'}}),
                ('/process-audio', {'content': b'audio', 'headers': {'content-type': 'audio/mp4', 'x-veya-source-language': 'en-IN'}}),
            ]
            for path, options in calls:
                with self.subTest(path=path):
                    self.assertEqual(client.post(path, **options).status_code, 402)

    def test_stream_rejects_missing_subscription(self):
        app.state.subscriptions = FakeStore([])
        with patch('server.app.verified_firebase_socket', return_value={'uid': 'user'}):
            with TestClient(app).websocket_connect('/stream') as socket:
                self.assertEqual(socket.receive_json()['type'], 'error')
                self.assertEqual(socket.receive()['code'], 4402)

    def test_tone_requests_are_authenticated_and_validated(self):
        app.state.subscriptions = FakeStore([])
        app.state.metrics = MagicMock()
        app.state.sarvam_client = MagicMock()
        client = TestClient(app)
        payload = {'original_text': 'Hello', 'english_text': 'Hello', 'source_language': 'en-IN', 'tone': 'gen-z'}
        body = base64.urlsafe_b64encode(json.dumps(payload).encode())
        headers = {'content-type': 'application/octet-stream'}
        with patch('server.app.verified_firebase_user', return_value={'uid': 'user'}):
            self.assertEqual(client.post('/styles-raw', content=body, headers=headers).status_code, 402)
            with patch('server.app.require_premium', new=AsyncMock(return_value={'status': 'active'})), \
                 patch('server.app.enforce_processing_rate_limit', new=AsyncMock()), \
                 patch('server.app.ensure_sarvam'), \
                 patch('server.app.sarvam_tone', new=AsyncMock(return_value='Hey!')) as tone:
                response = client.post('/styles-raw', content=body, headers=headers)
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.json(), {'tone': 'gen-z', 'text': 'Hey!'})
                tone.assert_awaited_once()
                payload['tone'] = 'unsupported'
                invalid = base64.urlsafe_b64encode(json.dumps(payload).encode())
                self.assertEqual(client.post('/styles-raw', content=invalid, headers=headers).status_code, 400)


if __name__ == '__main__':
    unittest.main()
