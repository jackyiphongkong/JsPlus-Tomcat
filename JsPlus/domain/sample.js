var System = Java.type('java.lang.System');
var TomcatScriptConsole = Java.type('com.killcoding.jsplus.tomcat.TomcatScriptConsole');
var GZIPInputStream = Java.type('java.util.zip.GZIPInputStream');
var ByteArrayInputStream = Java.type('java.io.ByteArrayInputStream');
var StandardCharsets = Java.type('java.nio.charset.StandardCharsets');
var String = Java.type('java.lang.String');
var JsString = Java.type('com.killcoding.jsplus.JsString');
var ByteArrayOutputStream = Java.type('java.io.ByteArrayOutputStream');
var GZIPOutputStream = Java.type('java.util.zip.GZIPOutputStream');


function DomainMapping(){
   // java.lang.System.out.println("Request: " + TomcatScriptConsole.get().request);
}

// getParams() is merged over the mapping's own params, so the target returned
// here wins over the target column. Everything goes to Wikipedia except the
// /rw loopback: a rewritten request can only be proven on the wire by sending
// it back into this same Tomcat (plain connector), where preRequest()'s /echo
// branch reports what the upstream really received.
DomainMapping.prototype.getTarget = function(){
    // getParams() also runs outside a request (e.g. a management call), where
    // the console context is null — fall back to the plain target then.
    var console = TomcatScriptConsole.get();
    var request = (console === null || console === undefined) ? null : console.request;
    if (request !== null && request !== undefined
            && request.getRequestURI().indexOf('/rw/') === 0) {
        return "http://127.0.0.1:8080";
    }
    return "https://zh.wikipedia.org"; 
}

DomainMapping.prototype.getConnectTimeout = function(){
    return "60s"; 
}

DomainMapping.prototype.getForwardedHeaders = function(){
    return {
        // header_A: 'value_1',
        // header_B: 'value_2',
        // header_C: 'value_3'
    }; 
}

DomainMapping.prototype.getResponseHeaders = function(){
    return {
        // header_1: 'value_1',
        // header_2: 'value_2',
        // header_3: 'value_3'
    }; 
}

DomainMapping.getParams = function(){
    var domain = new DomainMapping();
    return {
        target: domain.getTarget(),
        connectTimeout: domain.getConnectTimeout(),
        forwardedHeaders: domain.getForwardedHeaders(),
        responseHeaders: domain.getResponseHeaders(),
        forwardedHeader: true,
        filterEnable: true
    };
}

// ============================================================================
// preRequest — called on the way out to the backend, before any upstream HTTP
// request is sent. The returned map has two mutually exclusive roles:
//
// A) Short-circuit — write a response and skip the upstream call entirely.
//      return null / undefined  → continue normal proxying to the upstream target
//      return { status:200, headers:{'Content-Type':'text/plain'}, body:'ok' }
//                               → write this response directly to the client
//
// B) Outbound request rewrite — the request is still forwarded, but with the
//    values below instead of the client's originals. A map carrying only these
//    keys does not short-circuit:
//
//      query          string   replace the whole query string; '' or null drops it
//      requestBody    string | byte[]   replace the POST/PUT body
//      requestHeaders object   case-insensitive overrides; a null value removes
//                              the header, any other value replaces it
//
//    Note the asymmetry: `body` means the RESPONSE body (short-circuit), while
//    `requestBody` means the outbound request body. If a map carries response
//    keys as well, the response wins and the rewrites are ignored (logged WARN).
//
//    The client body already drained by the proxy is exposed as
//    TomcatScriptConsole.get().requestBody (byte[]) so the hook can inspect it
//    before deciding what to send.
//
// The example below shows four common patterns:
//   1. Stub: /health always returns "ok" without hitting the backend.
//   2. Cache: look up a previously stored response in the Java Cache; on a hit
//             return it; on a miss return null so the request proxies through.
//   3. Rewrite: /rw/* is rewritten (query + body + headers) and then proxied.
//   4. Echo: /echo reports what actually arrived, used by the tests to prove
//            that a rewrite really reached the wire.
// ============================================================================
DomainMapping.preRequest = function() {
    var request = TomcatScriptConsole.get().request;
    var method  = request.getMethod();
    var uri     = request.getRequestURI();

    // Pattern 1 — stub: /health never touches the backend.
    if (uri === '/health') {
        return {
            status: 200,
            headers: { 'Content-Type': 'text/plain; charset=utf-8' },
            body: 'ok'
        };
    }

    // Test hooks — these two paths exercise the cache write/read cycle from
    // the same domain script that will later read the cache, so there is no
    // cross-scriptloader sharing issue.
    //   /prime  → write a known-good entry, then short-circuit 200 PRIMED
    //   /cached → read the entry; on hit return it, on miss return null
    if (uri === '/prime') {
        try {
            var Cache   = Java.type('com.killcoding.cache.Cache');
            var JsString = Java.type('com.killcoding.jsplus.JsString');
            var host    = request.getServerName();
            var cacheKey = 'domCache:' + host + ':/cached';
            var HashMap = Java.type('java.util.HashMap');
            var m = new HashMap();
            m.put('status', 200);
            var h = new HashMap();
            h.put('Content-Type', 'text/plain; charset=utf-8');
            m.put('headers', h);
            m.put('body', JsString.valueOf('CACHED').getBytes('UTF-8'));
            Cache.set(cacheKey, m, 60);
        } catch (e) {
            java.lang.System.err.println('[sample.js] /prime cache write failed: ' + e);
        }
        return { status: 200, headers: { 'Content-Type': 'text/plain; charset=utf-8' }, body: 'PRIMED' };
    }

    if (uri === '/cached') {
        try {
            var Cache = Java.type('com.killcoding.cache.Cache');
            var host  = request.getServerName();
            var cacheKey = 'domCache:' + host + ':/cached';
            var cached = Cache.get(cacheKey);
            if (cached !== null && cached !== undefined) {
                return cached;
            }
        } catch (e) {
            java.lang.System.err.println('[sample.js] /cached cache read failed: ' + e);
        }
        return null;
    }

    // Pattern 3 — outbound rewrite. Only rewrite keys are returned, so the proxy
    // forwards the (rewritten) request instead of short-circuiting.
    if (uri.indexOf('/rw/') === 0) {
        return {
            query: 'rw=1&injected=yes',
            requestBody: 'REWRITTEN-BODY',
            requestHeaders: {
                'X-Rewritten': 'yes',
                'User-Agent': 'jsplus-rewrite-test',
                'X-Drop-Me': null            // null = remove the header
            }
        };
    }

    // Pattern 4 — loopback echo. The /rw mapping targets this same server, so the
    // rewritten request comes back here as a fresh request; this branch reports
    // what the upstream really received. requestBody is the byte[] the proxy
    // already drained for this hop.
    if (uri === '/echo') {
        var received = TomcatScriptConsole.get().requestBody;
        var receivedText = '';
        if (received !== null && received !== undefined) {
            receivedText = new String(received, StandardCharsets.UTF_8);
        }
        var echoQuery = (request.getQueryString() === null) ? '' : request.getQueryString();
        var echoHeader = function(name) {
            var v = request.getHeader(name);
            return (v === null) ? '' : v;
        };
        return {
            status: 200,
            headers: { 'Content-Type': 'text/plain; charset=utf-8' },
            body: 'q=' + echoQuery
                + '|xr=' + echoHeader('X-Rewritten')
                + '|drop=' + echoHeader('X-Drop-Me')
                + '|ua=' + echoHeader('User-Agent')
                + '|body=' + receivedText
        };
    }

    // Pattern 2 — cache lookup. Only cache GET; build a stable cache key from
    // method + host + URI (+ query string if present). The Java Cache (from
    // JsPlus-Core) is reachable via Java.type; on a hit we replay the stored
    // {status, headers, body} map verbatim.
    if (method === 'GET') {
        var Cache = Java.type('com.killcoding.cache.Cache');
        var host = request.getServerName();
        var qs = request.getQueryString();
        var cacheKey = 'domCache:' + host + ':' + uri + (qs ? ('?' + qs) : '');
        var cached = Cache.get(cacheKey);
        if (cached !== null && cached !== undefined) {
            return cached;   // expected shape: {status, headers, body}
        }
        // On a miss, return null so the request proxies through. To populate
        // the cache, either:
        //   (a) have another management endpoint call Cache.set(key, value, ttlSec), or
        //   (b) hook the response in filter() and Cache.set(...) from there.
    }

    return null;
};

DomainMapping.filter = function(){
    var request = TomcatScriptConsole.get().request;
    var response = TomcatScriptConsole.get().response;
    var backendResponse = TomcatScriptConsole.get().backendResponse;
    var backendStream = TomcatScriptConsole.get().backendStream;
    var encoding = backendResponse.headers().firstValue("Content-Encoding").orElse("");
    var type = backendResponse.headers().firstValue("Content-Type").orElse("");
    var responseBytes = null;
    if(type.indexOf('text/html') > -1){ //&& request.getRequestURI() === '/wiki/'
        responseBytes = backendStream.readAllBytes();
        var plainText = null;   // decompressed, unmodified text — for cache
        if(encoding === 'gzip'){
            var gzis = new GZIPInputStream(new ByteArrayInputStream(responseBytes));
            var decompressed = gzis.readAllBytes();
            plainText = new String(decompressed, StandardCharsets.UTF_8);
            var text = plainText.concat("<!--Cleared-->");
            var textBytes = JsString.valueOf(text).getBytes('UTF-8');
            var baos = new ByteArrayOutputStream();
            var gzos = new GZIPOutputStream(baos);
            gzos.write(textBytes);
            gzos.close();
            var newBytes = baos.toByteArray();
            response.setContentLength(newBytes.length);
            writeCacheEntry(request, backendResponse, plainText);
            return newBytes;
        }else{
            plainText = new String(responseBytes, StandardCharsets.UTF_8);
            var text = plainText.concat("<!--Cleared-->");
            var newBytes = JsString.valueOf(text).getBytes('UTF-8');
            response.setContentLength(newBytes.length);
            writeCacheEntry(request, backendResponse, plainText);
            return newBytes;
        }
    }
    return responseBytes;
}

// writeCacheEntry — store the decompressed, unmodified HTML in the Java Cache
// so a later preRequest() call can short-circuit with the same body. We cache
// the *plain* (un-gzipped, no <!--Cleared-->) text on purpose: the short-circuit
// path writes raw bytes and sets its own Content-Type, so a gzip-encoded blob
// without a matching Content-Encoding header would corrupt the client.
//
// Cache.set semantics (JsPlus-Core): life >= 0 writes; 0 = never expire;
// negative = no-op. Cache.set(key, null, ...) is also a no-op.
function writeCacheEntry(request, backendResponse, plainText) {
    try {
        var method = request.getMethod();
        if (method !== 'GET') return;
        var uri  = request.getRequestURI();
        var host = request.getServerName();
        var qs   = request.getQueryString();
        var cacheKey = 'domCache:' + host + ':' + uri + (qs ? ('?' + qs) : '');

        var Cache  = Java.type('com.killcoding.cache.Cache');
        var HashMap = Java.type('java.util.HashMap');
        var responseMap = new HashMap();
        responseMap.put('status', Number(backendResponse.statusCode()));
        var headersMap = new HashMap();
        headersMap.put('Content-Type', 'text/html; charset=utf-8');
        responseMap.put('headers', headersMap);
        responseMap.put('body', JsString.valueOf(plainText).getBytes('UTF-8'));   // byte[]

        Cache.set(cacheKey, responseMap, 60);   // 60s TTL
    } catch (e) {
        // Never let a cache write failure break the proxy.
        java.lang.System.err.println('[sample.js] writeCacheEntry failed: ' + e);
    }
}

