import 'dart:convert';

import 'package:firebase_auth/firebase_auth.dart';
import 'package:http/http.dart' as http;

class SubscriptionStatus {
  final String status;
  final String? provider;
  final String plan;
  final DateTime? trialEndsAt;
  final bool enforcementEnabled;
  final String trialPriceInr;
  final String monthlyPriceInr;
  const SubscriptionStatus({
    required this.status,
    required this.provider,
    required this.plan,
    required this.trialEndsAt,
    required this.enforcementEnabled,
    required this.trialPriceInr,
    required this.monthlyPriceInr,
  });

  bool get isTrialing => status == 'trialing' || status == 'active';

  factory SubscriptionStatus.fromJson(Map<String, dynamic> data) =>
      SubscriptionStatus(
        status: data['status'] as String? ?? 'pending_payment',
        provider: data['provider'] as String?,
        plan: data['plan'] as String? ?? 'monthly',
        trialEndsAt: DateTime.tryParse(data['trial_ends_at'] as String? ?? ''),
        enforcementEnabled: data['enforcement_enabled'] as bool? ?? false,
        trialPriceInr: data['trial_price_inr'] as String? ?? '0',
        monthlyPriceInr: data['monthly_price_inr'] as String? ?? '129',
      );
}

class SubscriptionApi {
  final String baseUrl;
  const SubscriptionApi(this.baseUrl);

  Future<SubscriptionStatus> status() async {
    final response = await http
        .get(
          Uri.parse('$baseUrl/v1/subscription'),
          headers: {'Authorization': 'Bearer ${await _token()}'},
        )
        .timeout(const Duration(seconds: 10));
    if (response.statusCode != 200)
      throw StateError('Could not load subscription details.');
    return SubscriptionStatus.fromJson(
      jsonDecode(response.body) as Map<String, dynamic>,
    );
  }

  /// Validates a Google Play purchase on Veya's server before Premium is
  /// granted. The purchase token never becomes a local entitlement.
  Future<SubscriptionStatus> verifyGooglePlayPurchase({
    required String productId,
    required String purchaseToken,
  }) async {
    final response = await http
        .post(
          Uri.parse('$baseUrl/v1/subscription/google-play/verify'),
          headers: {
            'Authorization': 'Bearer ${await _token()}',
            'Content-Type': 'application/json',
          },
          body: jsonEncode({
            'product_id': productId,
            'purchase_token': purchaseToken,
          }),
        )
        .timeout(const Duration(seconds: 35));
    if (response.statusCode != 200)
      throw StateError('Google Play could not verify the subscription.');
    return SubscriptionStatus.fromJson(
      jsonDecode(response.body) as Map<String, dynamic>,
    );
  }

  Future<String> _token() async {
    final user = FirebaseAuth.instance.currentUser;
    if (user == null) throw StateError('Sign in is required.');
    final token = await user.getIdToken().timeout(const Duration(seconds: 8));
    if (token == null || token.isEmpty)
      throw StateError('Your session expired.');
    return token;
  }
}
