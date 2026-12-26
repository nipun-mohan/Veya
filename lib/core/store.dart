import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:firebase_auth/firebase_auth.dart';
import 'package:in_app_purchase/in_app_purchase.dart';
import 'package:in_app_purchase_android/in_app_purchase_android.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'models.dart';
import 'phone_profile.dart';
import 'platform.dart';
import 'subscription.dart';

class VeyaStore extends ChangeNotifier {
  final SharedPreferences prefs;
  VeyaStore(this.prefs);
  final secure = const FlutterSecureStorage();
  String uiLanguage = 'en-IN';
  String profileName = '';
  String phoneCountryCode = '+91', phoneNationalNumber = '';
  String get phoneNumber => phoneNationalNumber.isEmpty
      ? ''
      : '$phoneCountryCode$phoneNationalNumber';
  String language = 'en-IN', endpoint = '';
  double floatingIconScale = 1, floatingIconOpacity = .9;
  bool onboarded = false;
  bool accessibilityConsentAccepted = false;
  SubscriptionStatus? subscription;
  bool subscriptionLoading = false;
  bool _syncingPlayPurchases = false;
  List<String> allowedApps = [
    'com.whatsapp',
    'com.google.android.gm',
    'com.google.android.apps.messaging',
    'com.linkedin.android',
  ];
  Future<void> load() async {
    onboarded =
        (prefs.getBool('onboarded') ?? false) &&
        (prefs.getInt('setup_version') ?? 0) >= 3;
    language = prefs.getString('language') ?? 'en-IN';
    if (!languages.any((l) => l.code == language)) language = 'en-IN';
    uiLanguage = prefs.getString('uiLanguage') ?? 'en-IN';
    accessibilityConsentAccepted =
        prefs.getBool('accessibilityConsentAccepted') ?? false;
    profileName = prefs.getString('profileName') ?? '';
    if (!languages.any((l) => l.code == uiLanguage)) uiLanguage = 'en-IN';
    final profile = await secure.read(key: 'veya_profile_phone');
    if (profile != null) {
      try {
        final data = jsonDecode(profile) as Map<String, dynamic>;
        final parsed = PhoneProfile.parse(
          data['countryCode'] as String,
          data['nationalNumber'] as String,
        );
        if (parsed != null) {
          phoneCountryCode = parsed.countryCode;
          phoneNationalNumber = parsed.nationalNumber;
        }
      } catch (_) {
        /* Keep setup available if a stored profile is invalid. */
      }
    }
    final savedEndpoint = prefs.getString('endpoint');
    const builtEndpoint = String.fromEnvironment(
      'VEYA_API_URL',
      defaultValue: 'https://api.heyveya.app',
    );
    // A production app must never inherit a development or custom endpoint
    // that a previous build saved on the device. The gateway URL is public
    // configuration, but pinning it prevents recordings and ID tokens from
    // being sent to an arbitrary host after an upgrade.
    final normalizedSavedEndpoint = savedEndpoint?.trim() ?? '';
    final savedHost = Uri.tryParse(normalizedSavedEndpoint)?.host ?? '';
    final isDevelopmentEndpoint = savedHost.startsWith('192.168.');
    // Move earlier public Cloud Run addresses behind the protected custom
    // domain. Explicit custom endpoints remain untouched.
    final isRetiredGateway =
        savedHost == 'veya-gateway-233466884801.asia-south1.run.app' ||
        savedHost == 'veya-gateway-iy75dfhiia-el.a.run.app';
    endpoint = kReleaseMode
        ? builtEndpoint
        : normalizedSavedEndpoint.isNotEmpty &&
              !isDevelopmentEndpoint &&
              !isRetiredGateway
        ? normalizedSavedEndpoint
        : builtEndpoint;
    floatingIconScale = (prefs.getDouble('floatingIconScale') ?? 1)
        .clamp(.75, 1.35)
        .toDouble();
    floatingIconOpacity = (prefs.getDouble('floatingIconOpacity') ?? .9)
        .clamp(.35, 1)
        .toDouble();
    allowedApps = prefs.getStringList('allowedApps') ?? allowedApps;
    await syncNative();
    await refreshSubscription();
    notifyListeners();
  }

  VoiceLanguage get selectedLanguage => languages.firstWhere(
    (l) => l.code == language,
    orElse: () => languages.first,
  );
  Future<void> persist() async {
    await Future.wait([
      prefs.setBool('onboarded', onboarded),
      prefs.setString('language', language),
      prefs.setString('uiLanguage', uiLanguage),
      prefs.setString('profileName', profileName),
      prefs.setString('endpoint', endpoint),
      prefs.setDouble('floatingIconScale', floatingIconScale),
      prefs.setDouble('floatingIconOpacity', floatingIconOpacity),
      prefs.setStringList('allowedApps', allowedApps),
    ]);
    await syncNative();
    notifyListeners();
  }

  Future<void> syncNative() async {
    // The accessibility service normally retrieves a short-lived Firebase ID
    // token from the native SDK. Also hand the currently signed-in session to
    // it in memory: immediately after custom-token sign-in the service can be
    // active before native Firebase has restored its own state. This value is
    // never written to preferences or disk.
    final firebaseIdToken = await FirebaseAuth.instance.currentUser
        ?.getIdToken();
    await AndroidBridge.call('configure', {
      'endpoint': endpoint,
      'language': language,
      'uiLanguage': uiLanguage,
      'firebaseIdToken': firebaseIdToken,
      'allowedApps': allowedApps,
      'floatingIconScale': floatingIconScale,
      'floatingIconOpacity': floatingIconOpacity,
    });
  }

  /// Refresh the display state; the server independently enforces entitlement.
  Future<void> refreshSubscription() async {
    if (FirebaseAuth.instance.currentUser == null || endpoint.isEmpty) return;
    subscriptionLoading = true;
    notifyListeners();
    try {
      subscription = await SubscriptionApi(endpoint).status();
    } catch (_) {
      // Keep the last display state; server authorization remains authoritative.
    } finally {
      subscriptionLoading = false;
      notifyListeners();
    }
  }

  Future<void> syncPlayPurchases() async {
    if (_syncingPlayPurchases ||
        kIsWeb ||
        defaultTargetPlatform != TargetPlatform.android ||
        FirebaseAuth.instance.currentUser == null ||
        endpoint.isEmpty)
      return;
    _syncingPlayPurchases = true;
    try {
      final billing = InAppPurchase.instance;
      if (!await billing.isAvailable()) return;
      final response = await billing
          .getPlatformAddition<InAppPurchaseAndroidPlatformAddition>()
          .queryPastPurchases();
      if (response.error != null) return;
      for (final purchase in response.pastPurchases) {
        if (!{
              'veya_premium_monthly',
              'veya_premium_yearly',
            }.contains(purchase.productID) ||
            purchase.status == PurchaseStatus.pending ||
            purchase.verificationData.serverVerificationData.isEmpty)
          continue;
        try {
          final verified = await SubscriptionApi(endpoint)
              .verifyGooglePlayPurchase(
                productId: purchase.productID,
                purchaseToken: purchase.verificationData.serverVerificationData,
              );
          if (verified.isTrialing) {
            applySubscription(verified);
            if (purchase.pendingCompletePurchase)
              await billing.completePurchase(purchase);
            return;
          }
        } catch (_) {
          // Retry when Veya is opened again or through Restore purchase.
        }
      }
      await refreshSubscription();
    } catch (_) {
      // Play may be unavailable; the server remains authoritative.
    } finally {
      _syncingPlayPurchases = false;
    }
  }

  void applySubscription(SubscriptionStatus value) {
    subscription = value;
    notifyListeners();
  }

  Future<void> setUiLanguage(String code, {bool setSpeaking = false}) async {
    if (!languages.any((l) => l.code == code)) return;
    uiLanguage = code;
    if (setSpeaking) language = code;
    notifyListeners();
    await persist();
  }

  Future<void> setSpeakingLanguage(String code) async {
    if (!languages.any((l) => l.code == code)) return;
    language = code;
    notifyListeners();
    await persist();
  }

  Future<void> setProfileName(String value) async {
    profileName = value.trim();
    await prefs.setString('profileName', profileName);
    notifyListeners();
  }

  Future<void> acceptAccessibilityConsent() async {
    accessibilityConsentAccepted = true;
    await prefs.setBool('accessibilityConsentAccepted', true);
    notifyListeners();
  }

  Future<void> setFloatingIconAppearance({
    double? scale,
    double? opacity,
  }) async {
    if (scale != null) floatingIconScale = scale.clamp(.75, 1.35).toDouble();
    if (opacity != null) floatingIconOpacity = opacity.clamp(.35, 1).toDouble();
    // Persist these controls directly. Slider previews may be frequent, but a
    // direct write avoids losing the final value when the app is closed.
    await Future.wait([
      prefs.setDouble('floatingIconScale', floatingIconScale),
      prefs.setDouble('floatingIconOpacity', floatingIconOpacity),
    ]);
    notifyListeners();
    await syncNative();
  }

  Future<void> savePhone(PhoneProfile profile, {bool verified = false}) async {
    final trustedPhone = await secure.read(key: 'veya_trusted_device_phone');
    // A new number must never inherit another account's trusted-device state.
    if (trustedPhone != null && trustedPhone != profile.number) {
      await Future.wait([
        secure.delete(key: 'veya_trusted_device_phone'),
        secure.delete(key: 'veya_trusted_device_uid'),
      ]);
    }
    await secure.write(
      key: 'veya_profile_phone',
      value: jsonEncode({
        'countryCode': profile.countryCode,
        'nationalNumber': profile.nationalNumber,
        'verified': verified,
      }),
    );
    // A changed profile must never inherit a previously verified session.
    await secure.delete(key: 'veya_account_session');
    await secure.delete(key: 'veya_account_phone');
    phoneCountryCode = profile.countryCode;
    phoneNationalNumber = profile.nationalNumber;
    notifyListeners();
  }

  /// Returns true only when this exact number was verified on this device and
  /// Firebase still has the corresponding encrypted local session. This avoids
  /// another OTP after a local logout without allowing a different number to
  /// reuse the session.
  Future<bool> canResumeTrustedDevice(PhoneProfile profile) async {
    final trustedPhone = await secure.read(key: 'veya_trusted_device_phone');
    final trustedUid = await secure.read(key: 'veya_trusted_device_uid');
    final user = FirebaseAuth.instance.currentUser;
    if (trustedPhone != profile.number || trustedUid == null || user == null) {
      return false;
    }
    if (trustedUid != user.uid) return false;
    try {
      await user.getIdToken();
      return true;
    } catch (_) {
      return false;
    }
  }

  Future<void> rememberTrustedDevice(PhoneProfile profile, User user) async {
    await Future.wait([
      secure.write(key: 'veya_trusted_device_phone', value: profile.number),
      secure.write(key: 'veya_trusted_device_uid', value: user.uid),
    ]);
  }

  /// Clears Veya's active account state while retaining a device-bound Firebase
  /// session for the last verified number. Re-entering that exact number on the
  /// same device resumes silently; any other number still uses OTP.
  Future<void> logout() async {
    await Future.wait([
      prefs.setBool('onboarded', false),
      prefs.remove('profile_setup_step'),
      prefs.remove('phoneOtpVerified'),
      prefs.remove('profileName'),
      secure.delete(key: 'veya_profile_phone'),
      secure.delete(key: 'veya_account_session'),
      secure.delete(key: 'veya_account_phone'),
    ]);
    profileName = '';
    phoneCountryCode = '+91';
    phoneNationalNumber = '';
    subscription = null;
    await AndroidBridge.call('configure', {
      'endpoint': endpoint,
      'language': language,
      'uiLanguage': uiLanguage,
      'allowedApps': const <String>[],
      'floatingIconScale': floatingIconScale,
      'floatingIconOpacity': floatingIconOpacity,
    });
    notifyListeners();
  }
}
