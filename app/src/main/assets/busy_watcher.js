/* Tells the app when this page has requests open, so it can keep the phone
 * awake until they finish (see WakeLockKeeper.kt). Installed only while "Let
 * phone sleep when idle" is on.
 *
 * Covers every fetch and XMLHttpRequest, SillyTavern's and extensions' alike.
 * Replies are never copied, delayed or altered: a streamed reply is followed as
 * the page itself reads it. Any failure in here leaves the request untouched.
 *
 * An address that couldn't be reached last time doesn't count when it is tried
 * again, until its server answers something. Otherwise a page that keeps
 * retrying a server that is gone would keep the phone awake for good.
 *
 * An expression the app calls with a new document id. Returns the id in use, or
 * '' if this isn't a SillyTavern page.
 */
(function (documentId) {
    'use strict';
    var bridge = window.KiTavernBusy;
    if (!bridge || !document.getElementById('chat')) return '';
    if (window.__kiTavernBusyDocument) return window.__kiTavernBusyDocument;
    window.__kiTavernBusyDocument = documentId;

    // How often a request that is receiving data says so.
    var ACTIVE_EVERY_MS = 15000;
    // A response nobody starts reading by then counts as finished.
    var UNREAD_MS = 15000;
    var count = 0;
    // Addresses that couldn't be reached last time, with their server.
    var unreachable = new Map();
    // Open requests to those, not reported to the app: a function each -> server.
    var uncounted = new Map();

    // Any answer, even an error page, means the server is back.
    function serverAnswered(server) {
        unreachable.forEach(function (itsServer, address) {
            if (itsServer === server) unreachable.delete(address);
        });
        uncounted.forEach(function (itsServer, report) {
            if (itsServer !== server) return;
            uncounted.delete(report);
            report();
        });
    }

    function open(address) {
        var url = new URL(String(address), document.baseURI);
        if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
        // SillyTavern's own 10-minute "still logged in" ping isn't work.
        if (/\/api\/ping$/.test(url.pathname) && url.searchParams.has('extend')) return null;
        var key = String(++count), done = false, last = Date.now();
        var place = url.origin + url.pathname, reported = false, answered = false;
        function report() {
            reported = true;
            bridge.started(documentId, key,
                (url.origin === location.origin ? '' : url.host) + url.pathname);
        }
        if (unreachable.has(place)) uncounted.set(report, url.origin); else report();
        return {
            answered: function () {
                if (done || answered) return;
                answered = true;
                try { serverAnswered(url.origin); } catch (_) { }
            },
            active: function () {
                var now = Date.now();
                if (done || now - last < ACTIVE_EVERY_MS) return;
                last = now;
                try { bridge.active(documentId, key); } catch (_) { }
            },
            end: function (how) {
                if (done) return;
                done = true;
                uncounted.delete(report);
                if (how === 'failed' && !answered) unreachable.set(place, url.origin);
                if (!reported) return;
                try { bridge.ended(documentId, key, how); } catch (_) { }
            }
        };
    }
    function tryOpen(address) {
        try { return open(address); } catch (_) { return null; }
    }
    // Cancelled by the page (Stop, say), rather than given up on after a time limit.
    function cancelled(signal) {
        return !!signal && signal.aborted &&
            !(signal.reason && signal.reason.name === 'TimeoutError');
    }
    function define(object, name, descriptor) {
        descriptor.configurable = true;
        Object.defineProperty(object, name, descriptor);
    }

    // ---- fetch: open until the reply's body has been read, fails or is cancelled
    var R = Response.prototype, S = ReadableStream.prototype;
    var bodyOf = Object.getOwnPropertyDescriptor(R, 'body').get;
    var watchedBodies = new WeakSet();

    function watchReader(reader, request) {
        var read = reader.read, cancel = reader.cancel;
        define(reader, 'read', {writable: true, value: function () {
            var result = read.apply(reader, arguments);
            result.then(function (chunk) {
                if (chunk.done) request.end('done'); else request.active();
            }, function () { request.end('failed'); });
            return result;
        }});
        define(reader, 'cancel', {writable: true, value: function () {
            request.end('cancelled');
            return cancel.apply(reader, arguments);
        }});
        return reader;
    }
    function watchBody(body, request, reading) {
        if (watchedBodies.has(body)) return;
        watchedBodies.add(body);
        // Pipes read inside the browser, where it can't be seen: pass them a
        // stream that hands over each chunk of the body as it is asked for.
        function passThrough() {
            var reader = S.getReader.call(body);
            reading();
            return new ReadableStream({
                pull: function (controller) {
                    return reader.read().then(function (chunk) {
                        if (chunk.done) {
                            request.end('done');
                            controller.close();
                        } else {
                            request.active();
                            controller.enqueue(chunk.value);
                        }
                    }, function (error) {
                        request.end('failed');
                        throw error;
                    });
                },
                cancel: function (reason) {
                    request.end('cancelled');
                    return reader.cancel(reason);
                }
            }, {highWaterMark: 0});
        }
        define(body, 'getReader', {writable: true, value: function () {
            var reader = S.getReader.apply(body, arguments);
            reading();
            return watchReader(reader, request);
        }});
        define(body, 'cancel', {writable: true, value: function () {
            var result = S.cancel.apply(body, arguments);
            request.end('cancelled');
            return result;
        }});
        ['pipeThrough', 'pipeTo', 'tee', 'values', Symbol.asyncIterator].forEach(function (name) {
            if (typeof S[name] !== 'function') return;
            define(body, name, {writable: true, value: function () {
                // Already being read: fail exactly as the browser would.
                if (body.locked) return S[name].apply(body, arguments);
                var stream = passThrough();
                return S[name].apply(stream, arguments);
            }});
        });
    }
    function watchResponse(response, request) {
        if (!bodyOf.call(response)) { request.end('done'); return; }
        var unread = setTimeout(function () { request.end('unread'); }, UNREAD_MS);
        function reading() { clearTimeout(unread); }
        ['json', 'text', 'arrayBuffer', 'blob', 'formData', 'bytes'].forEach(function (name) {
            if (typeof R[name] !== 'function') return;
            define(response, name, {writable: true, value: function () {
                reading();
                var result = R[name].apply(response, arguments);
                result.then(function () { request.end('done'); },
                    function () { request.end('failed'); });
                return result;
            }});
        });
        define(response, 'body', {get: function () {
            var body = bodyOf.call(response);
            try { if (body) watchBody(body, request, reading); } catch (_) { }
            return body;
        }});
        define(response, 'clone', {writable: true, value: function () {
            var copy = R.clone.call(response);
            try { watchResponse(copy, request); } catch (_) { }
            return copy;
        }});
    }

    var realFetch = window.fetch;
    window.fetch = function (input, options) {
        var request = tryOpen(input instanceof Request ? input.url : input);
        var result = realFetch.apply(this, arguments);
        if (!request) return result;
        return result.then(function (response) {
            request.answered();
            try { watchResponse(response, request); } catch (_) { request.end('done'); }
            return response;
        }, function (error) {
            var signal = (options && options.signal) || (input instanceof Request && input.signal);
            request.end(cancelled(signal) ? 'cancelled' : 'failed');
            throw error;
        });
    };

    // ---- XMLHttpRequest (jQuery's $.ajax too): open until loadend
    var X = XMLHttpRequest.prototype, realOpen = X.open, realSend = X.send;
    var addresses = new WeakMap();
    X.open = function (method, url) {
        try { addresses.set(this, String(url)); } catch (_) { }
        return realOpen.apply(this, arguments);
    };
    X.send = function () {
        var request = addresses.has(this) ? tryOpen(addresses.get(this)) : null;
        if (!request) return realSend.apply(this, arguments);
        this.addEventListener('progress', function () { request.answered(); request.active(); });
        this.addEventListener('load', request.answered, {once: true});
        this.addEventListener('abort', function () { request.end('cancelled'); }, {once: true});
        ['error', 'timeout'].forEach(function (name) {
            this.addEventListener(name, function () { request.end('failed'); }, {once: true});
        }, this);
        this.addEventListener('loadend', function () { request.end('done'); }, {once: true});
        try {
            return realSend.apply(this, arguments);
        } catch (error) {
            request.end('failed');
            throw error;
        }
    };
    return documentId;
})
