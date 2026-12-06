package com.antigravity.keepalive

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface

/**
 * DocumentStart JS payload & bridge injected into both the main frame (antigravity.google.com)
 * and the cross-origin guest UI iframe (antigravity.static.usercontent.goog).
 *
 * Specifically targets the visibility checks verified in Antigravity's RemoteControlComponent
 * (`m_PGmR6b.js`: `isTabHidden() { return this.document.visibilityState === "hidden" }`)
 * and guest UI (`guest_main.js`: `document.visibilityState !== "hidden" && document.hasFocus()`).
 */
object KeepAliveJs {
    const val JS_BRIDGE_NAME = "AgKeepAliveBridge"

    const val DOCUMENT_START_SCRIPT = """
        (function() {
            if (window.__agKeepAliveInstalled) return;
            window.__agKeepAliveInstalled = true;

            // Compatibility polyfills for older Android System WebViews (e.g. Chromium < 128).
            // Prevents renderer hangs/crashes on /remote (m_Mc2QKe.js), / (m_SIH86.js), and guest.html iframe.
            try {
                if (typeof AbortSignal === 'function' && typeof AbortSignal.any !== 'function') {
                    AbortSignal.any = function(signals) {
                        var controller = new AbortController();
                        var raw = [];
                        if (signals) {
                            try {
                                raw = Array.from(signals);
                            } catch (_) {
                                raw = [];
                            }
                        }
                        var active = [];
                        for (var k = 0; k < raw.length; k++) {
                            var s = raw[k];
                            if (!s) continue;
                            if (s.aborted) {
                                try {
                                    controller.abort(s.reason);
                                } catch (_) {
                                    controller.abort();
                                }
                                return controller.signal;
                            }
                            active.push(s);
                        }
                        function onAbort(ev) {
                            for (var m = 0; m < active.length; m++) {
                                try {
                                    active[m].removeEventListener('abort', onAbort);
                                } catch (_) {}
                            }
                            var src = ev && ev.target;
                            try {
                                controller.abort(src && 'reason' in src ? src.reason : undefined);
                            } catch (_) {
                                controller.abort();
                            }
                        }
                        for (var n = 0; n < active.length; n++) {
                            active[n].addEventListener('abort', onAbort, { once: true });
                        }
                        return controller.signal;
                    };
                }

                if (typeof Promise === 'function' && typeof Promise.withResolvers !== 'function') {
                    Promise.withResolvers = function() {
                        var Ctor = typeof this === 'function' ? this : Promise;
                        var resolve, reject;
                        var promise = new Ctor(function(res, rej) {
                            resolve = res;
                            reject = rej;
                        });
                        return { promise: promise, resolve: resolve, reject: reject };
                    };
                }

                if (typeof Promise === 'function' && typeof Promise.try !== 'function') {
                    Promise.try = function(fn) {
                        var Ctor = typeof this === 'function' ? this : Promise;
                        var args = Array.prototype.slice.call(arguments, 1);
                        return new Ctor(function(resolve) {
                            resolve(fn.apply(undefined, args));
                        });
                    };
                }

                if (typeof URL === 'function' && typeof URL.canParse !== 'function') {
                    URL.canParse = function(url, base) {
                        try {
                            if (arguments.length >= 2 && base !== undefined) {
                                new URL(url, base);
                            } else {
                                new URL(url);
                            }
                            return true;
                        } catch (_) {
                            return false;
                        }
                    };
                }

                if (typeof Array.prototype.findLast !== 'function') {
                    Object.defineProperty(Array.prototype, 'findLast', {
                        configurable: true,
                        writable: true,
                        enumerable: false,
                        value: function(predicate, thisArg) {
                            for (var idx = this.length - 1; idx >= 0; idx--) {
                                if (predicate.call(thisArg, this[idx], idx, this)) {
                                    return this[idx];
                                }
                            }
                            return undefined;
                        }
                    });
                }

                if (typeof Array.prototype.findLastIndex !== 'function') {
                    Object.defineProperty(Array.prototype, 'findLastIndex', {
                        configurable: true,
                        writable: true,
                        enumerable: false,
                        value: function(predicate, thisArg) {
                            for (var idx = this.length - 1; idx >= 0; idx--) {
                                if (predicate.call(thisArg, this[idx], idx, this)) {
                                    return idx;
                                }
                            }
                            return -1;
                        }
                    });
                }

                // Android WebView lacks the Web Notification API; bridge it to native Android
                // notifications so task completion alerts appear in the system notification shade.
                function currentNotificationPermission() {
                    try {
                        if (window.AgKeepAliveBridge && typeof window.AgKeepAliveBridge.getNotificationPermission === 'function') {
                            return String(window.AgKeepAliveBridge.getNotificationPermission() || 'denied');
                        }
                    } catch (_) {}
                    return 'granted';
                }

                function dispatchNativeNotification(title, options) {
                    try {
                        if (window.AgKeepAliveBridge && typeof window.AgKeepAliveBridge.showWebNotification === 'function') {
                            var opts = options || {};
                            var body = opts.body ? String(opts.body) : '';
                            var tag = opts.tag ? String(opts.tag) : '';
                            window.AgKeepAliveBridge.showWebNotification(String(title || ''), body, tag);
                        }
                    } catch (_) {}
                }

                if (typeof window.Notification === 'undefined') {
                    var BridgedNotification = function(title, options) {
                        this.title = String(title || '');
                        this.options = options || {};
                        this.body = this.options.body ? String(this.options.body) : '';
                        this.tag = this.options.tag ? String(this.options.tag) : '';
                        this.onclick = null;
                        this.onclose = null;
                        this.onerror = null;
                        this.onshow = null;
                        if (currentNotificationPermission() === 'granted') {
                            dispatchNativeNotification(this.title, this.options);
                        }
                    };
                    BridgedNotification.prototype.close = function() {};
                    BridgedNotification.prototype.addEventListener = function() {};
                    BridgedNotification.prototype.removeEventListener = function() {};
                    Object.defineProperty(BridgedNotification, 'permission', {
                        configurable: true,
                        get: function() {
                            return currentNotificationPermission();
                        }
                    });
                    BridgedNotification.maxActions = 0;
                    BridgedNotification.requestPermission = function(cb) {
                        var perm = currentNotificationPermission();
                        if (typeof cb === 'function') {
                            try { cb(perm); } catch (_) {}
                        }
                        return Promise.resolve(perm);
                    };
                    window.Notification = BridgedNotification;
                }

                if (typeof ServiceWorkerRegistration === 'function' && ServiceWorkerRegistration.prototype) {
                    var origShowNotification = ServiceWorkerRegistration.prototype.showNotification;
                    ServiceWorkerRegistration.prototype.showNotification = function(title, options) {
                        if (currentNotificationPermission() === 'granted') {
                            dispatchNativeNotification(title, options);
                            return Promise.resolve();
                        }
                        if (typeof origShowNotification === 'function') {
                            return origShowNotification.apply(this, arguments);
                        }
                        return Promise.resolve();
                    };
                }
            } catch (e) {}

            function isKeepAliveActive() {
                try {
                    if (window.AgKeepAliveBridge && typeof window.AgKeepAliveBridge.isKeepAliveEnabled === 'function') {
                        return !!window.AgKeepAliveBridge.isKeepAliveEnabled();
                    }
                } catch (e) {}
                return window.__agKeepAliveFlag !== false;
            }

            function isInBackground() {
                try {
                    if (window.AgKeepAliveBridge && typeof window.AgKeepAliveBridge.isInBackground === 'function') {
                        return !!window.AgKeepAliveBridge.isInBackground();
                    }
                } catch (e) {}
                return !!window.__agInBackgroundFlag;
            }

            // Throttle animation frames while keep-alive keeps WebView running in background/screen-off,
            // saving CPU/GPU without breaking WebRTC timers or reporting the tab as hidden.
            try {
                if (typeof window.requestAnimationFrame === 'function') {
                    var origRAF = window.requestAnimationFrame.bind(window);
                    var origCancelRAF = typeof window.cancelAnimationFrame === 'function'
                        ? window.cancelAnimationFrame.bind(window)
                        : null;
                    var bgRafTimers = {};
                    var nextBgRafId = -1;
                    window.requestAnimationFrame = function(cb) {
                        if (isKeepAliveActive() && isInBackground() && typeof cb === 'function') {
                            var timerHandleId = nextBgRafId--;
                            bgRafTimers[timerHandleId] = setTimeout(function() {
                                delete bgRafTimers[timerHandleId];
                                try {
                                    cb(typeof performance !== 'undefined' && performance.now
                                        ? performance.now()
                                        : Date.now());
                                } catch (ignoredCbErr) {}
                            }, 1000);
                            return timerHandleId;
                        }
                        return origRAF(cb);
                    };
                    if (origCancelRAF) {
                        window.cancelAnimationFrame = function(id) {
                            if (typeof id === 'number' && id < 0 && bgRafTimers[id]) {
                                clearTimeout(bgRafTimers[id]);
                                delete bgRafTimers[id];
                                return;
                            }
                            return origCancelRAF(id);
                        };
                    }
                }
            } catch (e) {}

            try {
                Object.defineProperty(Document.prototype, 'visibilityState', {
                    configurable: true,
                    get: function() {
                        return (isKeepAliveActive() || !isInBackground()) ? 'visible' : 'hidden';
                    }
                });
                Object.defineProperty(Document.prototype, 'webkitVisibilityState', {
                    configurable: true,
                    get: function() {
                        return (isKeepAliveActive() || !isInBackground()) ? 'visible' : 'hidden';
                    }
                });
                Object.defineProperty(Document.prototype, 'hidden', {
                    configurable: true,
                    get: function() {
                        return (!isKeepAliveActive() && isInBackground());
                    }
                });
                Object.defineProperty(Document.prototype, 'webkitHidden', {
                    configurable: true,
                    get: function() {
                        return (!isKeepAliveActive() && isInBackground());
                    }
                });
                var origHasFocus = Document.prototype.hasFocus;
                Document.prototype.hasFocus = function() {
                    if (isKeepAliveActive()) return !isInBackground();
                    return origHasFocus ? origHasFocus.call(this) : !isInBackground();
                };
            } catch (e) {}

            function blockLifecycleEvent(e) {
                if (isKeepAliveActive()) {
                    e.stopImmediatePropagation();
                    e.stopPropagation();
                }
            }

            var blockedDocEvents = ['visibilitychange', 'webkitvisibilitychange', 'freeze', 'resume'];
            for (var i = 0; i < blockedDocEvents.length; i++) {
                document.addEventListener(blockedDocEvents[i], blockLifecycleEvent, true);
                window.addEventListener(blockedDocEvents[i], blockLifecycleEvent, true);
            }

            var blockedWinEvents = ['pagehide', 'blur'];
            for (var j = 0; j < blockedWinEvents.length; j++) {
                window.addEventListener(blockedWinEvents[j], blockLifecycleEvent, true);
            }

            var lastReportedHidden = false;
            function applyPowerStateToFrame(keepAlive, inBg) {
                window.__agKeepAliveFlag = !!keepAlive;
                window.__agInBackgroundFlag = !!inBg;
                var shouldHide = (!keepAlive && !!inBg);
                if (shouldHide && !lastReportedHidden) {
                    lastReportedHidden = true;
                    try { document.dispatchEvent(new Event('visibilitychange')); } catch (_) {}
                    try { window.dispatchEvent(new Event('pagehide')); } catch (_) {}
                    try { window.dispatchEvent(new Event('blur')); } catch (_) {}
                } else if (!shouldHide && lastReportedHidden) {
                    lastReportedHidden = false;
                    try { document.dispatchEvent(new Event('visibilitychange')); } catch (_) {}
                }
                try {
                    for (var f = 0; f < window.frames.length; f++) {
                        window.frames[f].postMessage({
                            type: '__ag_power_state',
                            keepAlive: !!keepAlive,
                            inBackground: !!inBg
                        }, '*');
                    }
                } catch (_) {}
            }

            window.__agNotifyPowerState = applyPowerStateToFrame;
            window.addEventListener('message', function(ev) {
                var data = ev && ev.data;
                if (data && data.type === '__ag_power_state') {
                    applyPowerStateToFrame(data.keepAlive, data.inBackground);
                }
            }, true);

            // Guard against Android Accessibility services (e.g. skip-ad tools) auto-clicking
            // offscreen "Skip to main content" links whose relative "#main-content" href resolves
            // against <base href="/"> and navigates away from the active /r/<uuid> session.
            var host = '';
            try { host = String(window.location && window.location.hostname || ''); } catch (ignoredHost) {}
            if (host.indexOf('antigravity.google') !== -1) {
                var SKIP_LINK_SELECTOR = 'a.skip-to-content-link, a[href="#main-content"]';
                var skipStyleInjected = false;
                var skipLinksNeutralized = 0;
                var skipObserver = null;

                function maybeDisconnectObserver() {
                    if (skipObserver && skipStyleInjected && skipLinksNeutralized > 0 && document.readyState === 'complete') {
                        skipObserver.disconnect();
                        skipObserver = null;
                    }
                }

                function ensureSkipLinkStyle() {
                    if (skipStyleInjected) return true;
                    if (document.getElementById('ag-hide-skip-link-style')) {
                        skipStyleInjected = true;
                        return true;
                    }
                    var parent = document.head || document.documentElement;
                    if (!parent) return false;
                    var style = document.createElement('style');
                    style.id = 'ag-hide-skip-link-style';
                    style.textContent = 'a.skip-to-content-link, a[href="#main-content"] { display: none !important; visibility: hidden !important; pointer-events: none !important; }';
                    parent.appendChild(style);
                    skipStyleInjected = true;
                    return true;
                }

                function neutralizeSkipLinks(root) {
                    var scope = root && root.querySelectorAll ? root : document;
                    if (!scope || !scope.querySelectorAll) return;
                    var links = scope.querySelectorAll(SKIP_LINK_SELECTOR);
                    for (var k = 0; k < links.length; k++) {
                        var el = links[k];
                        if (!el.dataset || el.dataset.agSkipNeutralized === '1') continue;
                        el.dataset.agSkipNeutralized = '1';
                        el.setAttribute('aria-hidden', 'true');
                        el.setAttribute('tabindex', '-1');
                        try { el.inert = true; } catch (ignoredInert) {}
                        if (el.style) {
                            el.style.setProperty('display', 'none', 'important');
                            el.style.setProperty('visibility', 'hidden', 'important');
                            el.style.setProperty('pointer-events', 'none', 'important');
                        }
                        skipLinksNeutralized++;
                    }
                    maybeDisconnectObserver();
                }

                document.addEventListener('click', function(e) {
                    var target = e.target;
                    var link = target && target.closest ? target.closest(SKIP_LINK_SELECTOR) : null;
                    if (link) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        e.stopPropagation();
                        neutralizeSkipLinks(document);
                    }
                }, true);

                ensureSkipLinkStyle();
                neutralizeSkipLinks(document);

                try {
                    skipObserver = new MutationObserver(function(mutations) {
                        ensureSkipLinkStyle();
                        for (var m = 0; m < mutations.length; m++) {
                            var added = mutations[m].addedNodes;
                            for (var a = 0; a < added.length; a++) {
                                var node = added[a];
                                if (node && node.nodeType === 1) {
                                    if (node.matches && node.matches(SKIP_LINK_SELECTOR)) {
                                        neutralizeSkipLinks(node.parentNode || document);
                                    } else if (node.querySelector) {
                                        neutralizeSkipLinks(node);
                                    }
                                }
                            }
                        }
                    });
                    skipObserver.observe(document, { childList: true, subtree: true });
                } catch (ignoredObs) {}

                document.addEventListener('DOMContentLoaded', function() {
                    ensureSkipLinkStyle();
                    neutralizeSkipLinks(document);
                }, true);

                window.addEventListener('load', function() {
                    ensureSkipLinkStyle();
                    neutralizeSkipLinks(document);
                    // Disconnect shortly after initial hydration even if no skip link was present
                    // to avoid observer callbacks during long streaming responses; CSS + click guard stay active.
                    if (skipObserver) {
                        setTimeout(function() {
                            if (skipObserver) {
                                skipObserver.disconnect();
                                skipObserver = null;
                            }
                        }, 15000);
                    }
                }, true);
            }
        })();
    """
}

class KeepAliveJsBridge(private val context: Context) {
    companion object {
        private const val TAG = "KeepAliveJsBridge"
    }

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var inBackground: Boolean = false

    @JavascriptInterface
    fun isKeepAliveEnabled(): Boolean = enabled

    @JavascriptInterface
    fun isInBackground(): Boolean = inBackground

    @JavascriptInterface
    fun getNotificationPermission(): String {
        val perm = if (WebNotificationHelper.hasNotificationPermission(context)) "granted" else "denied"
        Log.d(TAG, "getNotificationPermission() -> $perm")
        return perm
    }

    @JavascriptInterface
    fun showWebNotification(title: String?, body: String?, tag: String?) {
        Log.i(TAG, "showWebNotification(title=$title, tag=$tag)")
        WebNotificationHelper.show(context, title, body, tag)
    }
}
