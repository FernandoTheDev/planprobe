// Plan Probe — Frida payload.
// Loads the Billing module in an isolated class loader, asks Play for the
// requested product IDs and publishes the result back to Plan Probe.
// Read-only unless mode == "launch", which only opens the normal Play checkout.
var CONFIG = __PLANPROBE_CONFIG__;

Java.perform(function () {
    var TAG = "PlanProbeLive";
    var RESULT_ACTION = "com.kilocode.planprobe.LIVE_RESULT";
    var APP_PACKAGE = "com.kilocode.planprobe";
    var suffix = String(CONFIG.requestId).replace(/[^A-Za-z0-9_]/g, "").slice(0, 20);
    if (!/^[A-Za-z_]/.test(suffix)) suffix = "R" + suffix;
    var classPrefix = "com.planprobe.inject.";
    var completed = false;

    var Log = Java.use("android.util.Log");
    var ActivityThread = Java.use("android.app.ActivityThread");
    var Intent = Java.use("android.content.Intent");
    var ComponentName = Java.use("android.content.ComponentName");

    function log(message) {
        try {
            Log.i(TAG, String(message));
        } catch (_) { }
    }

    function text(value) {
        return value == null ? "" : String(value);
    }

    function sendToHost(kind, payload) {
        try {
            send({ type: kind, requestId: CONFIG.requestId, payload: payload });
        } catch (_) { }
    }

    function publish(result) {
        if (completed) return;
        completed = true;
        sendToHost("planprobe_result", result);
        try {
            var app = ActivityThread.currentApplication();
            if (app == null) throw new Error("Application context não disponível");
            var context = app.getApplicationContext();
            var jsonStr = JSON.stringify(result);
            if (jsonStr.length <= 450000) {
                var intent = Intent.$new();
                intent.setAction(RESULT_ACTION);
                intent.setComponent(ComponentName.$new(
                    APP_PACKAGE,
                    APP_PACKAGE + ".LiveResultReceiver"
                ));
                intent.putExtra("result_json", jsonStr);
                context.sendBroadcast(intent);
                log("RESULT_SENT:" + CONFIG.requestId + ":products=" + result.products.length);
            } else {
                log("RESULT_HOST_ONLY:" + CONFIG.requestId + ":size=" + jsonStr.length);
            }
            try {
                var openUi = Intent.$new();
                openUi.setClassName(APP_PACKAGE, APP_PACKAGE + ".ScannerActivity");
                openUi.setFlags(0x10000000 | 0x04000000);
                context.startActivity(openUi);
            } catch (openError) {
                log("OPEN_UI_ERROR:" + openError);
            }
        } catch (e) {
            log("PUBLISH_ERROR:" + CONFIG.requestId + ":" + e);
        }
        log("QUERY_DONE:" + CONFIG.requestId);
        sendToHost("planprobe_done", { requestId: CONFIG.requestId });
    }

    function fail(message, code) {
        publish({
            requestId: CONFIG.requestId,
            packageName: CONFIG.packageName,
            error: String(message),
            responseCode: code == null ? -1 : code,
            products: [],
            capturedIds: [],
            batchErrors: [],
            unreturnedIds: CONFIG.productIds || []
        });
    }

    // ------------------------------------------------------- passive capture
    function installPassiveHooks(capturedMap) {
        var ignored = {
            "com.android.vending.billing.IInAppBillingService": true,
            "subs": true, "inapp": true, "ITEM_ID_LIST": true, "SKU_DETAILS_LIST": true,
            "playBillingLibraryVersion": true, "playBillingLibraryVersion2": true,
            "enablePendingPurchases": true
        };
        ignored[CONFIG.packageName] = true;

        function recordId(id) {
            var s = text(id).trim();
            if (s.length >= 3 && s.length <= 100 && !ignored[s]
                    && /^[a-z0-9][a-z0-9._-]{1,98}[a-z0-9]$/.test(s)
                    && !/^[0-9]+(\.[0-9]+)+$/.test(s)
                    && !capturedMap[s]) {
                capturedMap[s] = true;
                log("CAPTURED_ID:" + s);
            }
        }

        function scanParcelBytes(bytes) {
            if (!bytes || bytes.length < 8) return;
            var current = "";
            for (var i = 0; i + 1 < bytes.length; i += 2) {
                var lo = bytes[i] & 0xff;
                var hi = bytes[i + 1] & 0xff;
                if (hi === 0 && lo >= 0x2d && lo <= 0x7a) {
                    current += String.fromCharCode(lo);
                } else {
                    if (current.length >= 3) recordId(current);
                    current = "";
                }
            }
            if (current.length >= 3) recordId(current);
        }

        try {
            var BinderProxy = Java.use("android.os.BinderProxy");
            BinderProxy.transact.implementation = function (code, data, reply, flags) {
                var result;
                try {
                    if (data != null && this.getInterfaceDescriptor() === "com.android.vending.billing.IInAppBillingService") {
                        var pos = data.dataPosition();
                        scanParcelBytes(data.marshall());
                        data.setDataPosition(pos);
                    }
                } catch (_) { }
                result = this.transact(code, data, reply, flags);
                try {
                    if (reply != null && this.getInterfaceDescriptor() === "com.android.vending.billing.IInAppBillingService") {
                        var rpos = reply.dataPosition();
                        scanParcelBytes(reply.marshall());
                        reply.setDataPosition(rpos);
                    }
                } catch (_) { }
                return result;
            };
        } catch (_) { }

        try {
            var JSONObject = Java.use("org.json.JSONObject");
            var kvRe = /"(?:product[_-]?id|sku|store_product_id|plan[_-]?id|subscription[_-]?id)"\s*:\s*"([a-z0-9][a-z0-9._-]{1,98}[a-z0-9])"/gi;
            JSONObject.$init.overload("java.lang.String").implementation = function (jsonStr) {
                try {
                    if (jsonStr != null && jsonStr.length > 20 && jsonStr.length < 250000) {
                        var s = String(jsonStr);
                        if (s.indexOf("sku") >= 0 || s.indexOf("product") >= 0 || s.indexOf("plan") >= 0) {
                            kvRe.lastIndex = 0;
                            var m;
                            while ((m = kvRe.exec(s)) !== null) recordId(m[1]);
                        }
                    }
                } catch (_) { }
                return this.$init(jsonStr);
            };
        } catch (_) { }
    }

    // ------------------------------------------------------------ main query
    function runQuery() {
        var app = ActivityThread.currentApplication();
        var context = app == null ? null : app.getApplicationContext();
        if (context == null) {
            fail("O processo alvo ainda não tem Application context.");
            return;
        }

        var isLaunchMode = CONFIG.mode === "launch";
        var capturedMap = {};
        if (!isLaunchMode && CONFIG.passiveCapture) installPassiveHooks(capturedMap);

        var DexClassLoader = Java.use("dalvik.system.DexClassLoader");
        var ClassLoader = Java.use("java.lang.ClassLoader");
        var Activity = Java.use("android.app.Activity");
        var ArrayList = Java.use("java.util.ArrayList");
        var List = Java.use("java.util.List");
        var Runnable = Java.use("java.lang.Runnable");
        var Handler = Java.use("android.os.Handler");
        var Looper = Java.use("android.os.Looper");

        var systemLoader = ClassLoader.getSystemClassLoader();
        // Use the boot loader as parent so the injected Billing classes never
        // resolve to the target app's own (possibly different) Billing version.
        var parentLoader = systemLoader.getParent();
        var loader = DexClassLoader.$new(
            CONFIG.moduleApk,
            context.getCodeCacheDir().getAbsolutePath(),
            null,
            parentLoader
        );

        // A dedicated ClassFactory bound to the module loader keeps every
        // generated callback class and interface inside that loader. Mixing
        // loaders causes ClassNotFoundException / cast failures.
        var factory = Java.ClassFactory.get(loader);
        var CF = factory;

        var BillingClient = CF.use("com.android.billingclient.api.BillingClient");
        var StateListener = CF.use("com.android.billingclient.api.BillingClientStateListener");
        var PurchaseListener = CF.use("com.android.billingclient.api.PurchasesUpdatedListener");
        var ResponseListener = CF.use("com.android.billingclient.api.ProductDetailsResponseListener");
        var QueryParams = CF.use("com.android.billingclient.api.QueryProductDetailsParams");
        var QueryProduct = CF.use("com.android.billingclient.api.QueryProductDetailsParams$Product");
        var BillingFlowParams = CF.use("com.android.billingclient.api.BillingFlowParams");
        var FlowProductParams = CF.use("com.android.billingclient.api.BillingFlowParams$ProductDetailsParams");
        var ProductDetails = CF.use("com.android.billingclient.api.ProductDetails");
        var OfferDetails = CF.use("com.android.billingclient.api.ProductDetails$SubscriptionOfferDetails");
        var PricingPhase = CF.use("com.android.billingclient.api.ProductDetails$PricingPhase");
        var OneTimeOffer = CF.use("com.android.billingclient.api.ProductDetails$OneTimePurchaseOfferDetails");
        var Purchase = CF.use("com.android.billingclient.api.Purchase");
        var AckParams = CF.use("com.android.billingclient.api.AcknowledgePurchaseParams");
        var AckListener = CF.use("com.android.billingclient.api.AcknowledgePurchaseResponseListener");

        var client = null;
        var products = [];
        var returnedIds = {};
        var queried = {};
        var batchErrors = [];
        var responseCode = -1;
        var debugMessage = "";
        var tasks = [];
        var currentTask = null;
        var passiveWaitDone = !CONFIG.passiveCapture;
        var inappScheduled = false;

        var initialIds = Array.isArray(CONFIG.productIds) ? CONFIG.productIds.slice() : [];
        for (var i = 0; i < initialIds.length; i++) queried[initialIds[i]] = true;
        if (initialIds.length > 0) enqueueBatches(initialIds, "subs");

        function enqueueBatches(ids, productType) {
            for (var start = 0; start < ids.length; start += 20) {
                tasks.push({
                    productType: productType,
                    ids: ids.slice(start, Math.min(start + 20, ids.length))
                });
            }
        }

        function finish(error) {
            if (completed) return;
            try { if (client != null) client.endConnection(); } catch (_) { }
            var capturedList = Object.keys(capturedMap);
            var allQueried = Object.keys(queried);
            var missing = [];
            for (var i = 0; i < allQueried.length; i++) {
                if (!returnedIds[allQueried[i]]) missing.push(allQueried[i]);
            }
            var result = {
                requestId: CONFIG.requestId,
                packageName: CONFIG.packageName,
                responseCode: responseCode,
                debugMessage: debugMessage,
                products: products,
                capturedIds: capturedList,
                batchErrors: batchErrors,
                unreturnedIds: missing
            };
            if (error) result.error = String(error);
            publish(result);
        }

        setTimeout(function () {
            if (!completed) finish("Timeout interno do script Frida.");
        }, 75000);

        function enqueueCapturedAndMaybeInapp() {
            var capturedKeys = Object.keys(capturedMap);
            var newCaptured = [];
            for (var i = 0; i < capturedKeys.length; i++) {
                if (!queried[capturedKeys[i]]) {
                    queried[capturedKeys[i]] = true;
                    newCaptured.push(capturedKeys[i]);
                }
            }
            if (newCaptured.length > 0) {
                enqueueBatches(newCaptured, "subs");
                return true;
            }
            if (CONFIG.queryInapp && !inappScheduled) {
                inappScheduled = true;
                var allIds = Object.keys(queried);
                var unreturned = [];
                for (var j = 0; j < allIds.length; j++) {
                    if (!returnedIds[allIds[j]]) unreturned.push(allIds[j]);
                }
                if (unreturned.length > 0) {
                    enqueueBatches(unreturned, "inapp");
                    return true;
                }
            }
            return false;
        }

        function parseProduct(pd, productType) {
            var productId = text(pd.getProductId());
            returnedIds[productId] = true;
            var item = {
                productId: productId,
                productType: productType,
                title: text(pd.getTitle()),
                description: text(pd.getDescription()),
                offers: []
            };
            if (productType === "inapp") {
                try {
                    var oneTimeObj = pd.getOneTimePurchaseOfferDetails();
                    if (oneTimeObj != null) {
                        var oneTime = Java.cast(oneTimeObj, OneTimeOffer);
                        item.oneTimeOffer = {
                            price: text(oneTime.getFormattedPrice()),
                            priceMicros: Number(text(oneTime.getPriceAmountMicros())),
                            currencyCode: text(oneTime.getPriceCurrencyCode())
                        };
                    }
                } catch (oneTimeError) {
                    log("ONE_TIME_ERROR:" + oneTimeError);
                }
            }
            try {
                var offersObject = pd.getSubscriptionOfferDetails();
                if (offersObject != null) {
                    var offers = Java.cast(offersObject, List);
                    for (var k = 0; k < offers.size(); k++) {
                        var offer = Java.cast(offers.get(k), OfferDetails);
                        var phasesObject = offer.getPricingPhases().getPricingPhaseList();
                        var phases = Java.cast(phasesObject, List);
                        var offerData = {
                            basePlanId: text(offer.getBasePlanId()),
                            offerId: text(offer.getOfferId()),
                            token: text(offer.getOfferToken()),
                            tags: [],
                            phases: [],
                            trial: false,
                            trialPeriod: "",
                            afterTrialPrice: ""
                        };
                        try {
                            var tagsObject = offer.getOfferTags();
                            if (tagsObject != null) {
                                var tags = Java.cast(tagsObject, List);
                                for (var t = 0; t < tags.size(); t++) offerData.tags.push(text(tags.get(t)));
                            }
                        } catch (tagError) {
                            log("TAG_ERROR:" + tagError);
                        }
                        for (var p = 0; p < phases.size(); p++) {
                            var phase = Java.cast(phases.get(p), PricingPhase);
                            var micros = Number(text(phase.getPriceAmountMicros()));
                            offerData.phases.push({
                                price: text(phase.getFormattedPrice()),
                                priceMicros: micros,
                                period: text(phase.getBillingPeriod()),
                                cycleCount: phase.getBillingCycleCount(),
                                recurrenceMode: phase.getRecurrenceMode()
                            });
                        }
                        if (offerData.phases.length > 1
                                && offerData.phases[0].priceMicros === 0
                                && offerData.phases[1].priceMicros > 0) {
                            offerData.trial = true;
                            offerData.trialPeriod = offerData.phases[0].period;
                            offerData.afterTrialPrice = offerData.phases[1].price;
                        }
                        item.offers.push(offerData);
                    }
                }
            } catch (offerError) {
                log("OFFER_ERROR:" + offerError);
            }
            return item;
        }

        var sharedResponseListener = CF.registerClass({
            name: classPrefix + "Details_" + suffix,
            implements: [ResponseListener],
            methods: {
                onProductDetailsResponse: function (billingResult, detailsList) {
                    var task = currentTask;
                    var code = billingResult.getResponseCode();
                    var msg = text(billingResult.getDebugMessage());
                    if (responseCode !== 0) {
                        responseCode = code;
                        debugMessage = msg;
                    }
                    if (code !== 0) {
                        batchErrors.push("[" + (task ? task.productType : "?") + "] code=" + code + ": " + msg);
                    } else if (detailsList != null) {
                        var details = Java.cast(detailsList, List);
                        for (var j = 0; j < details.size(); j++) {
                            try {
                                var product = Java.cast(details.get(j), ProductDetails);
                                products.push(parseProduct(product, task ? task.productType : "subs"));
                            } catch (itemError) {
                                log("DETAIL_PARSE_ERROR:" + itemError);
                            }
                        }
                    }
                    runNextTask();
                }
            }
        }).$new();

        function waitForPassiveIds(pollsLeft) {
            var found = Object.keys(capturedMap).length > 0;
            if (found || pollsLeft <= 0) {
                setTimeout(function () {
                    Java.perform(function () {
                        if (enqueueCapturedAndMaybeInapp()) runNextTask();
                        else finish(null);
                    });
                }, found ? 1500 : 0);
                return;
            }
            setTimeout(function () { waitForPassiveIds(pollsLeft - 1); }, 500);
        }

        function runNextTask() {
            if (completed) return;
            if (tasks.length === 0) {
                if (!passiveWaitDone) {
                    passiveWaitDone = true;
                    waitForPassiveIds(36);
                    return;
                }
                if (enqueueCapturedAndMaybeInapp()) {
                    runNextTask();
                    return;
                }
                finish(null);
                return;
            }

            currentTask = tasks.shift();
            var batch = ArrayList.$new();
            for (var i = 0; i < currentTask.ids.length; i++) {
                var productBuilder = QueryProduct.newBuilder();
                productBuilder.setProductId(currentTask.ids[i]);
                productBuilder.setProductType(currentTask.productType);
                batch.add(productBuilder.build());
            }
            var paramsBuilder = QueryParams.newBuilder();
            paramsBuilder.setProductList(batch);
            var params = paramsBuilder.build();
            client.queryProductDetailsAsync(params, sharedResponseListener);
        }

        // ---------------------------------------------------------- launch mode
        function findActiveActivity() {
            try {
                var at = ActivityThread.currentActivityThread();
                if (at == null) return null;
                var acts = at.mActivities.value;
                var it = acts.values().iterator();
                while (it.hasNext()) {
                    var rec = it.next();
                    var af = rec.getClass().getDeclaredField("activity");
                    af.setAccessible(true);
                    var act = Java.cast(af.get(rec), Activity);
                    if (act != null && !act.isFinishing() && !act.isDestroyed()) return act;
                }
            } catch (_) { }
            return null;
        }

        function launchBillingForProduct(pd, productType) {
            var builder = FlowProductParams.newBuilder();
            builder.setProductDetails(pd);
            if (productType === "subs") {
                var offersObj = pd.getSubscriptionOfferDetails();
                if (offersObj == null) {
                    fail("Produto sem ofertas de assinatura disponíveis.");
                    return;
                }
                var offers = Java.cast(offersObj, List);
                var wantBase = text(CONFIG.targetBasePlan);
                var wantOffer = text(CONFIG.targetOfferId);
                var chosen = null;
                for (var k = 0; k < offers.size(); k++) {
                    var o = Java.cast(offers.get(k), OfferDetails);
                    if (text(o.getBasePlanId()) === wantBase && text(o.getOfferId()) === wantOffer) {
                        chosen = o;
                        break;
                    }
                }
                if (chosen == null && wantOffer !== "") {
                    for (var k2 = 0; k2 < offers.size(); k2++) {
                        var o2 = Java.cast(offers.get(k2), OfferDetails);
                        if (text(o2.getOfferId()) === wantOffer) {
                            chosen = o2;
                            break;
                        }
                    }
                }
                if (chosen == null && offers.size() > 0) chosen = Java.cast(offers.get(0), OfferDetails);
                if (chosen == null) {
                    fail("Oferta não encontrada para " + CONFIG.targetProduct);
                    return;
                }
                builder.setOfferToken(chosen.getOfferToken());
            }

            var pdpList = ArrayList.$new();
            pdpList.add(builder.build());
            var flowBuilder = BillingFlowParams.newBuilder();
            flowBuilder.setProductDetailsParamsList(pdpList);
            var flowParams = flowBuilder.build();

            var mainHandler = Handler.$new(Looper.getMainLooper());
            var launchAttempts = 10;
            var launchRunnable = CF.registerClass({
                name: classPrefix + "Launch_" + suffix,
                implements: [Runnable],
                methods: {
                    run: function () {
                        var act = findActiveActivity();
                        if (act == null) {
                            if (launchAttempts > 0) {
                                launchAttempts--;
                                mainHandler.postDelayed(launchRunnable, 500);
                            } else {
                                fail("Nenhuma Activity ativa encontrada para abrir o Google Play.");
                            }
                            return;
                        }
                        var br = client.launchBillingFlow(act, flowParams);
                        var code = br.getResponseCode();
                        log("BILLING_FLOW_LAUNCHED:" + CONFIG.requestId + ":code=" + code);
                        if (code !== 0) {
                            fail("launchBillingFlow retornou " + code + ": " + text(br.getDebugMessage()), code);
                        } else {
                            completed = true;
                            log("QUERY_DONE:" + CONFIG.requestId);
                            sendToHost("planprobe_done", { requestId: CONFIG.requestId, launched: true });
                        }
                    }
                }
            }).$new();
            mainHandler.postDelayed(launchRunnable, 1200);
        }

        function runLaunchMode() {
            var pType = CONFIG.targetType || "subs";
            var batch = ArrayList.$new();
            var productBuilder = QueryProduct.newBuilder();
            productBuilder.setProductId(CONFIG.targetProduct);
            productBuilder.setProductType(pType);
            batch.add(productBuilder.build());
            var paramsBuilder = QueryParams.newBuilder();
            paramsBuilder.setProductList(batch);
            var params = paramsBuilder.build();
            var listener = CF.registerClass({
                name: classPrefix + "LaunchDetails_" + suffix,
                implements: [ResponseListener],
                methods: {
                    onProductDetailsResponse: function (billingResult, detailsList) {
                        var code = billingResult.getResponseCode();
                        if (code !== 0 || detailsList == null) {
                            fail("Falha ao consultar produto para checkout (" + code + "): "
                                    + text(billingResult.getDebugMessage()), code);
                            return;
                        }
                        var details = Java.cast(detailsList, List);
                        if (details.size() === 0) {
                            fail("Produto não retornou detalhes no Google Play: " + CONFIG.targetProduct);
                            return;
                        }
                        launchBillingForProduct(Java.cast(details.get(0), ProductDetails), pType);
                    }
                }
            }).$new();
            client.queryProductDetailsAsync(params, listener);
        }

        // ------------------------------------------------------------- purchase
        var ackListener = CF.registerClass({
            name: classPrefix + "Ack_" + suffix,
            implements: [AckListener],
            methods: {
                onAcknowledgePurchaseResponse: function (br) {
                    log("PURCHASE_ACK_CODE:" + br.getResponseCode() + ":" + text(br.getDebugMessage()));
                }
            }
        }).$new();

        var purchaseListener = CF.registerClass({
            name: classPrefix + "Purchases_" + suffix,
            implements: [PurchaseListener],
            methods: {
                onPurchasesUpdated: function (br, purchases) {
                    var code = br.getResponseCode();
                    log("PURCHASES_UPDATED:code=" + code);
                    if (code === 0 && purchases != null) {
                        var list = Java.cast(purchases, List);
                        for (var i = 0; i < list.size(); i++) {
                            try {
                                var p = Java.cast(list.get(i), Purchase);
                                if (!p.isAcknowledged()) {
                                    var ackBuilder = AckParams.newBuilder();
                                    ackBuilder.setPurchaseToken(p.getPurchaseToken());
                                    client.acknowledgePurchase(ackBuilder.build(), ackListener);
                                }
                            } catch (ackError) {
                                log("ACK_ERROR:" + ackError);
                            }
                        }
                    }
                }
            }
        }).$new();

        var clientBuilder = BillingClient.newBuilder(context);
        clientBuilder.setListener(purchaseListener);
        try { clientBuilder.enablePendingPurchases(); } catch (_) { }
        client = clientBuilder.build();

        var stateListener = CF.registerClass({
            name: classPrefix + "State_" + suffix,
            implements: [StateListener],
            methods: {
                onBillingSetupFinished: function (billingResult) {
                    responseCode = billingResult.getResponseCode();
                    debugMessage = text(billingResult.getDebugMessage());
                    if (responseCode !== 0) {
                        finish("startConnection retornou " + responseCode + ": " + debugMessage);
                        return;
                    }
                    log("BILLING_CONNECTED:" + CONFIG.requestId);
                    var mainHandler = Handler.$new(Looper.getMainLooper());
                    var queryRunnable = CF.registerClass({
                        name: classPrefix + "Query_" + suffix,
                        implements: [Runnable],
                        methods: {
                            run: function () {
                                if (isLaunchMode) runLaunchMode();
                                else runNextTask();
                            }
                        }
                    }).$new();
                    mainHandler.post(queryRunnable);
                },
                onBillingServiceDisconnected: function () {
                    if (!completed) finish("Billing service desconectado.");
                }
            }
        }).$new();
        client.startConnection(stateListener);
    }

    function waitForApplication(retries) {
        Java.perform(function () {
            try {
                var app = ActivityThread.currentApplication();
                if (app != null) {
                    runQuery();
                    return;
                }
                if (retries <= 0) {
                    fail("Application context não apareceu no processo alvo.");
                    return;
                }
                setTimeout(function () { waitForApplication(retries - 1); }, 500);
            } catch (e) {
                fail(e);
            }
        });
    }

    waitForApplication(20);
});
