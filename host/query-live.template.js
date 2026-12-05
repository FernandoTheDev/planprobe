// Runs inside the selected app process. Read-only ProductDetails query; never starts a purchase flow.
var CONFIG = __PLANPROBE_CONFIG__;

Java.perform(function () {
    var TAG = "PlanProbeLive";
    var suffix = String(CONFIG.requestId).replace(/[^A-Za-z0-9_]/g, "").slice(0, 20);
    if (!/^[A-Za-z_]/.test(suffix)) suffix = "R" + suffix;
    var classPrefix = "com.planprobe.inject.";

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

    function fail(message, code) {
        var result = {
            requestId: CONFIG.requestId,
            packageName: CONFIG.packageName,
            error: String(message),
            responseCode: code == null ? -1 : code,
            products: [],
            capturedIds: [],
            batchErrors: [],
            unreturnedIds: CONFIG.productIds || []
        };
        publish(result);
    }

    function publish(result) {
        sendToHost("planprobe_result", result);
        try {
            var app = ActivityThread.currentApplication();
            if (app == null) throw new Error("Application context ainda não está disponível");
            var context = app.getApplicationContext();
            var jsonStr = JSON.stringify(result);
            if (jsonStr.length <= 450000) {
                var intent = Intent.$new();
                intent.setAction("com.kilocode.planprobe.LIVE_RESULT");
                intent.setComponent(ComponentName.$new(
                    "com.kilocode.planprobe",
                    "com.kilocode.planprobe.LiveResultReceiver"
                ));
                intent.putExtra("result_json", jsonStr);
                context.sendBroadcast(intent);
                log("RESULT_SENT:" + CONFIG.requestId + ":products=" + result.products.length);
            } else {
                log("RESULT_HOST_ONLY:" + CONFIG.requestId + ":size=" + jsonStr.length);
            }

            var openUi = Intent.$new();
            openUi.setClassName("com.kilocode.planprobe", "com.kilocode.planprobe.ScannerActivity");
            openUi.setFlags(0x10000000 | 0x04000000);
            context.startActivity(openUi);
            log("QUERY_DONE:" + CONFIG.requestId);
            sendToHost("planprobe_done", { requestId: CONFIG.requestId });
        } catch (e) {
            log("PUBLISH_ERROR:" + CONFIG.requestId + ":" + e);
            sendToHost("planprobe_done", { requestId: CONFIG.requestId, publishError: String(e) });
        }
    }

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
                try {
                    if (data != null && this.getInterfaceDescriptor() === "com.android.vending.billing.IInAppBillingService") {
                        var pos = data.dataPosition();
                        scanParcelBytes(data.marshall());
                        data.setDataPosition(pos);
                    }
                } catch (_) { }
                return this.transact(code, data, reply, flags);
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
                            while ((m = kvRe.exec(s)) !== null) {
                                recordId(m[1]);
                            }
                        }
                    }
                } catch (_) { }
                return this.$init(jsonStr);
            };
        } catch (_) { }
    }

    function runQuery() {
        var app = Java.use("android.app.ActivityThread").currentApplication();
        var context = app == null ? null : app.getApplicationContext();
        if (context == null) {
            fail("O processo alvo ainda não tem Application context.");
            return;
        }

        var isLaunchMode = CONFIG.mode === "launch";
        var capturedMap = {};
        if (!isLaunchMode && CONFIG.passiveCapture) {
            installPassiveHooks(capturedMap);
        }

        var DexClassLoader = Java.use("dalvik.system.DexClassLoader");
        var ClassLoader = Java.use("java.lang.ClassLoader");
        var Activity = Java.use("android.app.Activity");
        var ArrayList = Java.use("java.util.ArrayList");
        var List = Java.use("java.util.List");
        var Runnable = Java.use("java.lang.Runnable");
        var Handler = Java.use("android.os.Handler");
        var Looper = Java.use("android.os.Looper");

        var loader = DexClassLoader.$new(
            CONFIG.moduleApk,
            context.getCodeCacheDir().getAbsolutePath(),
            null,
            ClassLoader.getSystemClassLoader()
        );

        Java.classFactory.loader = loader;
        var BillingClient = Java.use("com.android.billingclient.api.BillingClient");
        var StateListener = Java.use("com.android.billingclient.api.BillingClientStateListener");
        var PurchaseListener = Java.use("com.android.billingclient.api.PurchasesUpdatedListener");
        var ResponseListener = Java.use("com.android.billingclient.api.ProductDetailsResponseListener");
        var QueryParams = Java.use("com.android.billingclient.api.QueryProductDetailsParams");
        var QueryProduct = Java.use("com.android.billingclient.api.QueryProductDetailsParams$Product");
        var BillingFlowParams = Java.use("com.android.billingclient.api.BillingFlowParams");
        var FlowProductParams = Java.use("com.android.billingclient.api.BillingFlowParams$ProductDetailsParams");
        var ProductDetails = Java.use("com.android.billingclient.api.ProductDetails");
        var OfferDetails = Java.use("com.android.billingclient.api.ProductDetails$SubscriptionOfferDetails");
        var PricingPhase = Java.use("com.android.billingclient.api.ProductDetails$PricingPhase");
        var OneTimeOffer = Java.use("com.android.billingclient.api.ProductDetails$OneTimePurchaseOfferDetails");

        var client = null;
        var products = [];
        var returnedIds = {};
        var batchErrors = [];
        var responseCode = -1;
        var debugMessage = "";
        var completed = false;
        var passiveWaitDone = !CONFIG.passiveCapture;

        var initialIds = Array.isArray(CONFIG.productIds) ? CONFIG.productIds.slice() : [];
        var queriedSet = {};
        for (var i = 0; i < initialIds.length; i++) queriedSet[initialIds[i]] = true;

        var tasks = [];
        function enqueueBatches(ids, productType) {
            for (var start = 0; start < ids.length; start += 20) {
                tasks.push({
                    productType: productType,
                    ids: ids.slice(start, Math.min(start + 20, ids.length))
                });
            }
        }

        if (initialIds.length > 0) {
            enqueueBatches(initialIds, "subs");
        }

        var inappScheduled = false;
        var taskCounter = 0;

        function finish(error) {
            if (completed) return;
            completed = true;
            try { if (client != null) client.endConnection(); } catch (_) { }
            var capturedList = Object.keys(capturedMap);
            var allQueried = Object.keys(queriedSet);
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

        function enqueueCapturedAndMaybeInapp() {
            var capturedKeys = Object.keys(capturedMap);
            var newCaptured = [];
            for (var i = 0; i < capturedKeys.length; i++) {
                if (!queriedSet[capturedKeys[i]]) {
                    queriedSet[capturedKeys[i]] = true;
                    newCaptured.push(capturedKeys[i]);
                }
            }
            if (newCaptured.length > 0) {
                enqueueBatches(newCaptured, "subs");
                return true;
            }
            if (CONFIG.queryInapp && !inappScheduled) {
                inappScheduled = true;
                var allIds = Object.keys(queriedSet);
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

        function parseProduct(product, productType) {
            var productId = text(product.getProductId());
            returnedIds[productId] = true;
            var item = {
                productId: productId,
                productType: productType,
                title: text(product.getTitle()),
                description: text(product.getDescription()),
                offers: []
            };
            if (productType === "inapp") {
                var oneTimeObj = product.getOneTimePurchaseOfferDetails();
                if (oneTimeObj != null) {
                    var oneTime = Java.cast(oneTimeObj, OneTimeOffer);
                    item.oneTimeOffer = {
                        price: text(oneTime.getFormattedPrice()),
                        priceMicros: Number(text(oneTime.getPriceAmountMicros())),
                        currencyCode: text(oneTime.getPriceCurrencyCode())
                    };
                }
            }
            var offersObject = product.getSubscriptionOfferDetails();
            if (offersObject != null) {
                var offers = Java.cast(offersObject, List);
                for (var k = 0; k < offers.size(); k++) {
                    var offer = Java.cast(offers.get(k), OfferDetails);
                    var phasesObject = offer.getPricingPhases().getPricingPhaseList();
                    var phases = Java.cast(phasesObject, List);
                    var offerData = {
                        basePlanId: text(offer.getBasePlanId()),
                        offerId: text(offer.getOfferId()),
                        tags: [],
                        phases: [],
                        trial: false,
                        trialPeriod: "",
                        afterTrialPrice: ""
                    };
                    var tagsObject = offer.getOfferTags();
                    if (tagsObject != null) {
                        var tags = Java.cast(tagsObject, List);
                        for (var t = 0; t < tags.size(); t++) offerData.tags.push(text(tags.get(t)));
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
            return item;
        }

        function waitForPassiveIds(pollsLeft, foundAny) {
            if (foundAny || Object.keys(capturedMap).length > 0) {
                setTimeout(function () {
                    Java.perform(function () {
                        if (enqueueCapturedAndMaybeInapp()) runNextTask();
                        else finish(null);
                    });
                }, 2000);
                return;
            }
            if (pollsLeft <= 0) {
                finish(null);
                return;
            }
            setTimeout(function () {
                waitForPassiveIds(pollsLeft - 1, Object.keys(capturedMap).length > 0);
            }, 500);
        }

        var currentTask = null;
        var sharedResponseListener = Java.registerClass({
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

        function runNextTask() {
            if (tasks.length === 0) {
                if (!passiveWaitDone) {
                    passiveWaitDone = true;
                    waitForPassiveIds(36, Object.keys(capturedMap).length > 0);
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
                batch.add(QueryProduct.newBuilder()
                    .setProductId(currentTask.ids[i])
                    .setProductType(currentTask.productType)
                    .build());
            }
            var params = QueryParams.newBuilder().setProductList(batch).build();
            client.queryProductDetailsAsync(params, sharedResponseListener);
        }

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
            var builder = FlowProductParams.newBuilder().setProductDetails(pd);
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
                if (chosen == null && offers.size() > 0) {
                    chosen = Java.cast(offers.get(0), OfferDetails);
                }
                if (chosen == null) {
                    fail("Oferta não encontrada para " + CONFIG.targetProduct);
                    return;
                }
                builder.setOfferToken(chosen.getOfferToken());
            }

            var pdpList = ArrayList.$new();
            pdpList.add(builder.build());
            var flowParams = BillingFlowParams.newBuilder().setProductDetailsParamsList(pdpList).build();

            var mainHandler = Handler.$new(Looper.getMainLooper());
            var launchAttempts = 10;
            var launchRunnable = Java.registerClass({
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
            batch.add(QueryProduct.newBuilder()
                .setProductId(CONFIG.targetProduct)
                .setProductType(pType)
                .build());
            var params = QueryParams.newBuilder().setProductList(batch).build();
            var listener = Java.registerClass({
                name: classPrefix + "LaunchDetails_" + suffix,
                implements: [ResponseListener],
                methods: {
                    onProductDetailsResponse: function (billingResult, detailsList) {
                        var code = billingResult.getResponseCode();
                        if (code !== 0 || detailsList == null) {
                            fail("Falha ao consultar produto para checkout (" + code + "): " + text(billingResult.getDebugMessage()), code);
                            return;
                        }
                        var details = Java.cast(detailsList, List);
                        if (details.size() === 0) {
                            fail("Produto não retornou detalhes no Google Play: " + CONFIG.targetProduct);
                            return;
                        }
                        var pd = Java.cast(details.get(0), ProductDetails);
                        launchBillingForProduct(pd, pType);
                    }
                }
            }).$new();
            client.queryProductDetailsAsync(params, listener);
        }

        var Purchase = Java.use("com.android.billingclient.api.Purchase");
        var AckParams = Java.use("com.android.billingclient.api.AcknowledgePurchaseParams");
        var AckListener = Java.use("com.android.billingclient.api.AcknowledgePurchaseResponseListener");

        var ackListener = Java.registerClass({
            name: classPrefix + "Ack_" + suffix,
            implements: [AckListener],
            methods: {
                onAcknowledgePurchaseResponse: function (br) {
                    log("PURCHASE_ACK_CODE:" + br.getResponseCode() + ":" + text(br.getDebugMessage()));
                }
            }
        }).$new();

        var purchaseListener = Java.registerClass({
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
                                    var ack = AckParams.newBuilder().setPurchaseToken(p.getPurchaseToken()).build();
                                    client.acknowledgePurchase(ack, ackListener);
                                }
                            } catch (e) {
                                log("ACK_ERROR:" + e);
                            }
                        }
                    }
                }
            }
        }).$new();
        client = BillingClient.newBuilder(context).setListener(purchaseListener).enablePendingPurchases().build();

        var stateListener = Java.registerClass({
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
                    var queryRunnable = Java.registerClass({
                        name: classPrefix + "Query_" + suffix,
                        implements: [Runnable],
                        methods: { run: function () { if (isLaunchMode) runLaunchMode(); else runNextTask(); } }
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
                var app = Java.use("android.app.ActivityThread").currentApplication();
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
