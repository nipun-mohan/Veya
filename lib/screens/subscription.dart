import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:crypto/crypto.dart';
import 'package:firebase_auth/firebase_auth.dart';
import 'package:flutter/material.dart';
import 'package:in_app_purchase/in_app_purchase.dart';
import 'package:in_app_purchase_android/in_app_purchase_android.dart';
import 'package:in_app_purchase_android/billing_client_wrappers.dart';
import 'package:intl/intl.dart';
import '../core/store.dart';
import '../core/subscription.dart';
import 'privacy_policy.dart';

const _monthly = 'veya_premium_monthly';
const _yearly = 'veya_premium_yearly';
const _productIds = {_monthly, _yearly};

class SubscriptionScreen extends StatefulWidget {
  final VeyaStore store;
  const SubscriptionScreen({super.key, required this.store});
  @override
  State<SubscriptionScreen> createState() => _SubscriptionScreenState();
}

class _SubscriptionScreenState extends State<SubscriptionScreen>
    with WidgetsBindingObserver {
  final _billing = InAppPurchase.instance;
  final Map<String, ProductDetails> _products = {};
  StreamSubscription<List<PurchaseDetails>>? _purchases;
  String _selected = _yearly;
  String? _problem;
  bool _loading = true, _buying = false;
  Timer? _checkoutTimer;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _purchases = _billing.purchaseStream.listen(
      _onPurchases,
      onError: (_) {
        if (mounted) setState(() => _buying = false);
        _message('Google Play Billing is unavailable.', error: true);
      },
    );
    _load();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _checkoutTimer?.cancel();
    _purchases?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && _buying) {
      _checkoutTimer?.cancel();
      _checkoutTimer = Timer(const Duration(seconds: 3), () {
        if (mounted && _buying) setState(() => _buying = false);
      });
    }
  }

  SubscriptionOfferDetailsWrapper? _offer(ProductDetails? product) {
    if (product is! GooglePlayProductDetails ||
        product.subscriptionIndex == null)
      return null;
    return product.productDetails.subscriptionOfferDetails?[product
        .subscriptionIndex!];
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _problem = null;
    });
    try {
      if (!await _billing.isAvailable())
        throw StateError(
          'Google Play Billing is not available on this device.',
        );
      final result = await _billing.queryProductDetails(_productIds);
      if (result.error != null) throw StateError(result.error!.message);
      if (result.productDetails.isEmpty)
        throw StateError('Premium plans are not available yet.');
      _products.clear();
      for (final item in result.productDetails) {
        final existing = _products[item.id];
        if (existing == null ||
            (_offer(item)?.offerId != null &&
                _offer(existing)?.offerId == null)) {
          _products[item.id] = item;
        }
      }
      if (!_products.containsKey(_selected)) _selected = _products.keys.first;
    } catch (error) {
      _problem = error.toString().replaceFirst('Bad state: ', '');
    }
    if (mounted) setState(() => _loading = false);
  }

  Future<void> _buy() async {
    final product = _products[_selected];
    if (product == null) return;
    final uid = FirebaseAuth.instance.currentUser?.uid;
    if (uid == null) {
      _message('Please sign in before subscribing.', error: true);
      return;
    }
    setState(() => _buying = true);
    try {
      final opened = await _billing.buyNonConsumable(
        purchaseParam: PurchaseParam(
          productDetails: product,
          applicationUserName: sha256.convert(utf8.encode(uid)).toString(),
        ),
      );
      if (!opened) throw StateError('Google Play could not open checkout.');
    } catch (error) {
      if (mounted) setState(() => _buying = false);
      _message(error.toString().replaceFirst('Bad state: ', ''), error: true);
    }
  }

  Future<void> _restore() async {
    setState(() => _buying = true);
    try {
      if (Platform.isAndroid) {
        final response = await _billing
            .getPlatformAddition<InAppPurchaseAndroidPlatformAddition>()
            .queryPastPurchases();
        if (response.error != null) throw StateError(response.error!.message);
        final purchases = response.pastPurchases
            .where((purchase) => _productIds.contains(purchase.productID))
            .toList();
        if (purchases.isEmpty) {
          _message('No purchases found for this Google Play account.');
        } else {
          await _onPurchases(purchases);
        }
      } else {
        await _billing.restorePurchases();
        _message('Checking for previous purchases.');
      }
    } catch (_) {
      _message('Could not restore purchases. Please try again.', error: true);
    }
    if (mounted) setState(() => _buying = false);
  }

  Future<void> _onPurchases(List<PurchaseDetails> purchases) async {
    for (final purchase in purchases) {
      if (!_productIds.contains(purchase.productID)) continue;
      var verified = false;
      try {
        if (purchase.status == PurchaseStatus.pending) {
          if (mounted) setState(() => _buying = true);
          continue;
        }
        if (purchase.status == PurchaseStatus.error) {
          _message(
            purchase.error?.message ?? 'The purchase was not completed.',
            error: true,
          );
          continue;
        }
        if (purchase.status == PurchaseStatus.canceled) {
          _message('Purchase canceled. You have not been charged.');
          continue;
        }
        if (purchase.status == PurchaseStatus.purchased ||
            purchase.status == PurchaseStatus.restored) {
          final token = purchase.verificationData.serverVerificationData;
          if (token.isEmpty)
            throw StateError('Google Play did not return a purchase token.');
          final status = await SubscriptionApi(widget.store.endpoint)
              .verifyGooglePlayPurchase(
                productId: purchase.productID,
                purchaseToken: token,
              );
          verified = status.isTrialing;
          widget.store.applySubscription(status);
          _message(
            status.isTrialing
                ? 'Veya Premium is active. Thank you!'
                : 'No active Premium subscription was confirmed.',
            error: !status.isTrialing,
          );
        }
      } catch (_) {
        _message(
          'We could not confirm this purchase yet. Try Restore purchase.',
          error: true,
        );
      } finally {
        _checkoutTimer?.cancel();
        if (verified && purchase.pendingCompletePurchase)
          await _billing.completePurchase(purchase);
        if (mounted) setState(() => _buying = false);
      }
    }
  }

  void _message(String value, {bool error = false}) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(value),
        backgroundColor: error
            ? const Color(0xFFB42318)
            : const Color(0xFF261046),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (widget.store.subscription?.isTrialing == true) return _active();
    return Scaffold(
      backgroundColor: const Color(0xFF10130E),
      body: SafeArea(
        child: _loading
            ? const Center(
                child: CircularProgressIndicator(color: Color(0xFFFFB32B)),
              )
            : ListView(
                padding: const EdgeInsets.fromLTRB(24, 12, 24, 32),
                children: [
                  Align(
                    alignment: Alignment.topRight,
                    child: IconButton(
                      tooltip: 'Close',
                      onPressed: () => Navigator.of(context).maybePop(),
                      icon: const Icon(
                        Icons.close_rounded,
                        color: Colors.white70,
                      ),
                    ),
                  ),
                  const SizedBox(height: 4),
                  const Center(
                    child: CircleAvatar(
                      radius: 47,
                      backgroundColor: Color(0xFFFFB32B),
                      child: Icon(
                        Icons.workspace_premium_rounded,
                        size: 58,
                        color: Color(0xFF261046),
                      ),
                    ),
                  ),
                  const SizedBox(height: 28),
                  const Text(
                    'Unlimited voice.\nUnmistakably you.',
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      color: Colors.white,
                      fontSize: 36,
                      height: 1.05,
                      letterSpacing: -1.4,
                      fontWeight: FontWeight.w900,
                    ),
                  ),
                  const SizedBox(height: 30),
                  const _Benefit('Unlimited voice typing in your chosen apps'),
                  const _Benefit('All supported languages and writing styles'),
                  const _Benefit('Priority access to new Veya tools'),
                  const SizedBox(height: 24),
                  if (_problem != null)
                    _Problem(_problem!, _load)
                  else ...[
                    _Plan(
                      _products[_yearly],
                      'Yearly',
                      _yearlySavings == null
                          ? 'Yearly billing'
                          : 'Save $_yearlySavings%',
                      _selected == _yearly,
                      () => setState(() => _selected = _yearly),
                      badge: _yearlySavings == null
                          ? null
                          : 'BEST VALUE · $_yearlySavings% OFF',
                      priceDetail: _products[_yearly] == null
                          ? null
                          : '${_currency(_products[_yearly]!, (_renewalPrice(_products[_yearly]) ?? 0) / 12)}/mo',
                      comparison: _yearlySavings == null
                          ? null
                          : _currency(
                              _products[_yearly]!,
                              _renewalPrice(_products[_monthly])! * 12,
                            ),
                    ),
                    const SizedBox(height: 14),
                    _Plan(
                      _products[_monthly],
                      'Monthly',
                      _offerCaption(_products[_monthly]) ??
                          'Flexible monthly plan',
                      _selected == _monthly,
                      () => setState(() => _selected = _monthly),
                      priceDetail: _offerCaption(_products[_monthly]) == null
                          ? 'per month'
                          : null,
                    ),
                    const SizedBox(height: 27),
                    FilledButton(
                      onPressed: _buying ? null : _buy,
                      style: FilledButton.styleFrom(
                        backgroundColor: const Color(0xFFFFB32B),
                        foregroundColor: const Color(0xFF261046),
                        minimumSize: const Size.fromHeight(62),
                      ),
                      child: _buying
                          ? const SizedBox(
                              width: 22,
                              height: 22,
                              child: CircularProgressIndicator(
                                strokeWidth: 2.5,
                              ),
                            )
                          : Text(
                              'Continue · ${_products[_selected]?.price ?? ''}${_offerCaption(_products[_selected]) == null ? (_selected == _yearly ? ' / year' : ' / month') : ''}',
                              style: const TextStyle(
                                fontSize: 16,
                                fontWeight: FontWeight.w900,
                              ),
                            ),
                    ),
                    const SizedBox(height: 16),
                    const Text(
                      'Renews automatically until you cancel. Billed through Google Play in your local currency. Cancel anytime in Google Play › Subscriptions.',
                      textAlign: TextAlign.center,
                      style: TextStyle(
                        color: Colors.white60,
                        height: 1.45,
                        fontSize: 12,
                      ),
                    ),
                    const SizedBox(height: 14),
                    Wrap(
                      alignment: WrapAlignment.center,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        TextButton(
                          onPressed: _buying ? null : _restore,
                          style: TextButton.styleFrom(
                            foregroundColor: Colors.white70,
                            disabledForegroundColor: Colors.white38,
                          ),
                          child: const Text('Restore purchase'),
                        ),
                        const Text(
                          '·',
                          style: TextStyle(color: Colors.white60),
                        ),
                        TextButton(
                          onPressed: () => _openLegal(terms: true),
                          style: TextButton.styleFrom(
                            foregroundColor: Colors.white70,
                          ),
                          child: const Text('Terms'),
                        ),
                        const Text(
                          '·',
                          style: TextStyle(color: Colors.white60),
                        ),
                        TextButton(
                          onPressed: () => _openLegal(terms: false),
                          style: TextButton.styleFrom(
                            foregroundColor: Colors.white70,
                          ),
                          child: const Text('Privacy'),
                        ),
                      ],
                    ),
                  ],
                ],
              ),
      ),
    );
  }

  String? _offerCaption(ProductDetails? product) {
    final offer = _offer(product);
    if (offer?.offerId == null || offer!.pricingPhases.length < 2) return null;
    final first = offer.pricingPhases.first;
    final renewal = offer.pricingPhases.last;
    final match = RegExp(r'^P(\d+)([DWMY])$').firstMatch(first.billingPeriod);
    if (match == null) return null;
    final unit = {
      'D': 'day',
      'W': 'week',
      'M': 'month',
      'Y': 'year',
    }[match.group(2)]!;
    final count = int.parse(match.group(1)!);
    return '${first.formattedPrice} for $count $unit${count == 1 ? '' : 's'}, then ${renewal.formattedPrice}/month';
  }

  double? _renewalPrice(ProductDetails? product) {
    if (product == null) return null;
    final phases = _offer(product)?.pricingPhases;
    return phases != null && phases.isNotEmpty
        ? phases.last.priceAmountMicros / 1000000
        : product.rawPrice;
  }

  String _currency(ProductDetails product, double amount) =>
      NumberFormat.currency(
        locale: Localizations.localeOf(context).toString(),
        name: product.currencyCode,
        symbol: product.currencySymbol,
      ).format(amount);

  int? get _yearlySavings {
    final monthly = _products[_monthly];
    final yearly = _products[_yearly];
    if (monthly == null ||
        yearly == null ||
        monthly.currencyCode != yearly.currencyCode)
      return null;
    final month = _renewalPrice(monthly);
    final year = _renewalPrice(yearly);
    if (month == null || year == null || month <= 0 || year >= month * 12)
      return null;
    return ((1 - year / (month * 12)) * 100).floor();
  }

  void _openLegal({required bool terms}) => Navigator.push(
    context,
    MaterialPageRoute(builder: (_) => PrivacyPolicyScreen(terms: terms)),
  );

  Widget _active() => Scaffold(
    appBar: AppBar(title: const Text('Veya Premium')),
    body: Center(
      child: Padding(
        padding: const EdgeInsets.all(28),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(
              Icons.workspace_premium_rounded,
              size: 66,
              color: Color(0xFFFF9D1B),
            ),
            const SizedBox(height: 16),
            const Text(
              'Premium is active',
              style: TextStyle(fontSize: 26, fontWeight: FontWeight.w900),
            ),
            const SizedBox(height: 8),
            const Text(
              'Manage or cancel your subscription in Google Play.',
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 20),
            OutlinedButton(
              onPressed: _restore,
              child: const Text('Restore purchases'),
            ),
          ],
        ),
      ),
    ),
  );
}

class _Benefit extends StatelessWidget {
  final String value;
  const _Benefit(this.value);
  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 18),
    child: Row(
      children: [
        const Icon(
          Icons.check_circle_rounded,
          color: Color(0xFFFFB32B),
          size: 28,
        ),
        const SizedBox(width: 14),
        Expanded(
          child: Text(
            value,
            style: const TextStyle(
              color: Colors.white,
              fontSize: 14,
              height: 1.25,
            ),
          ),
        ),
      ],
    ),
  );
}

class _Plan extends StatelessWidget {
  final ProductDetails? product;
  final String label, caption;
  final String? badge, priceDetail, comparison;
  final bool selected;
  final VoidCallback onTap;
  const _Plan(
    this.product,
    this.label,
    this.caption,
    this.selected,
    this.onTap, {
    this.badge,
    this.priceDetail,
    this.comparison,
  });
  @override
  Widget build(BuildContext context) => Stack(
    clipBehavior: Clip.none,
    children: [
      Padding(
        padding: EdgeInsets.only(top: badge == null ? 0 : 12),
        child: InkWell(
          onTap: product == null ? null : onTap,
          borderRadius: BorderRadius.circular(24),
          child: Container(
            padding: EdgeInsets.fromLTRB(20, badge == null ? 20 : 25, 20, 20),
            decoration: BoxDecoration(
              color: selected
                  ? const Color(0xFF20271D)
                  : const Color(0xFF191D17),
              borderRadius: BorderRadius.circular(24),
              border: Border.all(
                color: selected
                    ? const Color(0xFFFFB32B)
                    : const Color(0xFF363B34),
                width: selected ? 2.5 : 1.5,
              ),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(
                      selected
                          ? Icons.radio_button_checked_rounded
                          : Icons.radio_button_off_rounded,
                      color: selected
                          ? const Color(0xFFFFB32B)
                          : Colors.white38,
                      size: 27,
                    ),
                    const SizedBox(width: 14),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            label,
                            style: const TextStyle(
                              color: Colors.white,
                              fontSize: 18,
                              fontWeight: FontWeight.w900,
                            ),
                          ),
                          const SizedBox(height: 3),
                          Wrap(
                            spacing: 6,
                            children: [
                              if (comparison != null)
                                Text(
                                  comparison!,
                                  style: const TextStyle(
                                    color: Colors.white54,
                                    fontSize: 12,
                                    decoration: TextDecoration.lineThrough,
                                    decorationColor: Colors.white70,
                                    decorationThickness: 2,
                                  ),
                                ),
                              Text(
                                caption,
                                style: const TextStyle(
                                  color: Colors.white60,
                                  fontSize: 12,
                                ),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                    Column(
                      crossAxisAlignment: CrossAxisAlignment.end,
                      children: [
                        Text(
                          product?.price ?? 'Unavailable',
                          style: const TextStyle(
                            color: Colors.white,
                            fontSize: 18,
                            fontWeight: FontWeight.w900,
                          ),
                        ),
                        if (priceDetail != null)
                          Text(
                            priceDetail!,
                            style: const TextStyle(
                              color: Colors.white60,
                              fontSize: 11,
                            ),
                          ),
                      ],
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
      if (badge != null)
        Positioned(
          left: 18,
          top: 0,
          child: Container(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
            decoration: BoxDecoration(
              color: const Color(0xFFFFB32B),
              borderRadius: BorderRadius.circular(20),
            ),
            child: Text(
              badge!,
              style: const TextStyle(
                color: Color(0xFF261046),
                fontSize: 10,
                fontWeight: FontWeight.w900,
              ),
            ),
          ),
        ),
    ],
  );
}

class _Problem extends StatelessWidget {
  final String value;
  final VoidCallback retry;
  const _Problem(this.value, this.retry);
  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.all(20),
    decoration: BoxDecoration(
      color: const Color(0xFF20271D),
      borderRadius: BorderRadius.circular(20),
    ),
    child: Column(
      children: [
        const Icon(
          Icons.info_outline_rounded,
          color: Color(0xFFFFB32B),
          size: 30,
        ),
        const SizedBox(height: 10),
        Text(
          value,
          textAlign: TextAlign.center,
          style: const TextStyle(color: Colors.white70),
        ),
        TextButton(
          onPressed: retry,
          child: const Text(
            'Try again',
            style: TextStyle(color: Color(0xFFFFC45C)),
          ),
        ),
      ],
    ),
  );
}
