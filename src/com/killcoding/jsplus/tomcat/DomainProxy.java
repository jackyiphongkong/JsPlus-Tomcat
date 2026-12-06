/*******************************************************************************
The MIT License (MIT)

Copyright (c) 2024 KILLCODING.COM

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
*****************************************************************************/
package com.killcoding.jsplus.tomcat;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import com.killcoding.log.Logger;
import com.killcoding.log.LoggerFactory;
import org.apache.catalina.connector.ClientAbortException;
import java.util.HashMap;
import java.util.IllegalFormatException;
import java.util.LinkedHashMap;
import com.killcoding.tool.ConfigProperties;
import com.killcoding.cache.Cache;
import com.killcoding.datasource.CacheDriverExecutor;
import com.killcoding.datasource.Clock;
import com.killcoding.ext.Json;
import com.killcoding.tool.CommonTools;

/**
 * Reverse-proxy gateway filter: maps {@code domain:port(/uri-prefix)} to a
 * target URL (see {@code domain_mapping_param}), forwards the request and
 * relays the response.
 * <p>
 * Supported modes: {@code forward} (HTTP relay), {@code redirect}
 * (302 to the target) and {@code internal} (server-side dispatch into a local
 * webapp via RequestDispatcher). A domain script may transform the request
 * context ({@code getParams}) and the response ({@code filter}) when
 * {@code scriptEnable} is set. URI-scoped mappings ({@code uri} column)
 * take precedence over the blank-uri catch-all mapping.
 */
public class DomainProxy implements Filter {

	private Logger log = null;

	public static String FILTER_NAME = "TomcatServerDomainProxyFilter";

	private static final Set<String> REQUEST_HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
			"proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length", "expect");

	private static final Set<String> RESPONSE_HOP_BY_HOP = Set.of("connection", "keep-alive", "proxy-authenticate",
			"proxy-authorization", "te", "trailer", "transfer-encoding", "upgrade", "content-length");

	private static ConfigProperties config = new ConfigProperties();

	/** Reusable HttpClients per connect timeout; owned by this servlet (never shared via the global Cache). */
	private static final ConcurrentHashMap<Long, HttpClient> HTTP_CLIENTS = new ConcurrentHashMap<Long, HttpClient>();

	/** Fallback connect timeout (ms) when the configured value is not positive. */
	private static final long DEFAULT_PROXY_CONNECT_TIMEOUT_MS = 60000L;

	/** Cache key prefix for a domain:port mapping (blank-uri / catch-all config). */
	private static final String DOMAIN_PORT_KEY_PREFIX = "DomainProxy.domainPort.";

	/** Cache key prefix for a domain:port:uri mapping (uri-prefix-specific config). */
	private static final String DOMAIN_URI_KEY_PREFIX = "DomainProxy.domainUri.";

	/** URI-prefix registry: "domain:port" -> configured non-blank uri prefixes.
	 *  Sorted descending so the longest matching prefix is picked first. */
	private static final ConcurrentHashMap<String, java.util.TreeSet<String>> URI_PREFIX_REGISTRY =
			new ConcurrentHashMap<String, java.util.TreeSet<String>>();

	/** B14 fix: guards every TreeSet mutation/iteration so a concurrent mapping
	 *  update can never throw ConcurrentModificationException in matchUri(). */
	private static final Object URI_PREFIX_REGISTRY_LOCK = new Object();

	/**
	 * Normalise a uri mapping value: trim, drop a bare "/", ensure a leading "/",
	 * strip a trailing "/". Blank (or "/") means catch-all (all URIs under the
	 * domain:port match) and is stored as "".
	 */
	static String normalizeUri(String uri) {
		if (uri == null) {
			return "";
		}
		String u = uri.trim();
		if (u.isEmpty() || u.equals("/")) {
			return "";
		}
		if (!u.startsWith("/")) {
			u = "/" + u;
		}
		if (u.length() > 1 && u.endsWith("/")) {
			u = u.substring(0, u.length() - 1);
		}
		return u;
	}

	/** Cache key for the blank-uri (catch-all) mapping of a domain:port. */
	private static String domainPortKey(String domain, String port) {
		return String.format("%s%s:%s", DOMAIN_PORT_KEY_PREFIX, domain, port);
	}

	/** Cache key for the uri-prefix mapping of a domain:port:uri. */
	private static String domainUriKey(String domain, String port, String uri) {
		return String.format("%s%s:%s:%s", DOMAIN_URI_KEY_PREFIX, domain, port, uri);
	}

	/** Human-readable URI for logs (blank shows as {@code *}). */
	private static String uriDisplay(String uri) {
		if (uri == null || uri.isEmpty()) {
			return "";
		}
		return uri.startsWith("/") ? uri : "/" + uri;
	}

	/** Registers the URI prefix so {@link #matchUri} can resolve it without the DB. */
	private static void registerUri(String domain, String port, String uri) {
		if (uri == null || uri.isEmpty()) {
			return;
		}
		String key = String.format("%s:%s", domain, port);
		synchronized (URI_PREFIX_REGISTRY_LOCK) {
			java.util.TreeSet<String> set = URI_PREFIX_REGISTRY.computeIfAbsent(key,
					k -> new java.util.TreeSet<String>());
			set.add(uri);
		}
	}

	/** Unregisters a URI prefix after its mapping is removed. */
	private static void unregisterUri(String domain, String port, String uri) {
		if (uri == null || uri.isEmpty()) {
			return;
		}
		String key = String.format("%s:%s", domain, port);
		synchronized (URI_PREFIX_REGISTRY_LOCK) {
			java.util.TreeSet<String> set = URI_PREFIX_REGISTRY.get(key);
			if (set == null) {
				return;
			}
			set.remove(uri);
			if (set.isEmpty()) {
				URI_PREFIX_REGISTRY.remove(key);
			}
		}
	}

	/** Longest-prefix match of a request path against the configured uri mappings
	 *  for domain:port; returns the matched uri prefix or null when none matches. */
	/**
	 * Resolves the uri-prefix mapping for a request path: longest registered
	 * prefix wins, otherwise the blank-uri (catch-all) mapping applies.
	 */
	private static String matchUri(String domain, String port, String requestPath) {
		String key = String.format("%s:%s", domain, port);
		java.util.TreeSet<String> set = URI_PREFIX_REGISTRY.get(key);
		if (set == null || set.isEmpty()) {
			return null;
		}
		synchronized (URI_PREFIX_REGISTRY_LOCK) {
			java.util.Iterator<String> it = set.descendingIterator();
			while (it.hasNext()) {
				String prefix = it.next();
				if (requestPath.equals(prefix) || requestPath.startsWith(prefix + "/")) {
					return prefix;
				}
			}
		}
		return null;
	}

	/** Servlet-filter constructor: creates the logger; config comes via {@link #setParams(Map)}. */
	public DomainProxy() {
		super();
		log = LoggerFactory.getLogger(this.getClass());
	}

	// Called once during server startup (TomcatServer config load); no concurrent writes.
	/** Applies the {@code DomainProxy} configuration block at startup. */
	public static void setParams(final Map params) {
		config.putAllAndReturnSelf(params);
	}

	/** No-op: the shared config is set once by {@link TomcatServer}. */
	@Override
	public void init(FilterConfig filterConfig) throws ServletException {
		// No-op: the shared config is set once by TomcatServer.setParams(...).
	}

	/** No-op: no per-filter resources are held. */
	@Override
	public void destroy() {
		// No-op.
	}

	/**
	 * Filter entry point: resolves the mapping for the request (uri-prefix then
	 * catch-all) and dispatches forward / redirect / internal modes. Non-REQUEST
	 * dispatches pass straight through.
	 */
	@Override
	public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
			throws ServletException, IOException {
		HttpServletRequest request = (HttpServletRequest) servletRequest;
		HttpServletResponse response = (HttpServletResponse) servletResponse;

		// Only the original REQUEST dispatch runs proxy resolution. Internal
		// FORWARD dispatches (mode=internal) must fall straight through to the
		// target webapp: the forwarded request keeps the original URI (e.g.
		// /test/), so matching it again would re-forward forever.
		if (request.getDispatcherType() != DispatcherType.REQUEST) {
			chain.doFilter(servletRequest, servletResponse);
			return;
		}

		String domain = request.getServerName();
		String port = request.getLocalPort() + "";
		long begin = System.currentTimeMillis();
		try {
			putConsoleParams(request, response);
			ConfigProperties domainCp = resolveDomainConfig(request, response);
			if (domainCp == null) {
				// No proxy mapping for this domain:port[:uri] — pass the request
				// through the chain so the local webapp (default servlet / JSP)
				// serves it.
				chain.doFilter(servletRequest, servletResponse);
				return;
			}
			applyDomainScript(domainCp, domain, port);

			String target = domainCp.getString("target");
			if (CommonTools.isBlank(target)) {
				safeSendError(request,response, 502, "Target domain not found.");
				return;
			}

			// The uri-scoped mapping prefix (e.g. "/test_default") is stripped
			// from the request path before it is appended to the target base.
			String matchedUri = matchUri(domain, port, request.getRequestURI());
			String mode = domainCp.getString("mode", "Forward");

			// Internal (same-JVM) dispatch: forwards to a local webapp context
			// (the target's path component, e.g. /default_a) without a second
			// HTTP round-trip; the browser URL keeps the mapped prefix.
			// Cross-context dispatch must go through ServletContext.getContext()
			// + the target context's RequestDispatcher (a bare
			// request.getRequestDispatcher("/default_a/...") only searches the
			// current ROOT context and 404s even with setCrossContext(true)).
			if ("internal".equalsIgnoreCase(mode)) {
				String targetPath = targetPathOf(target);
				if (targetPath == null) {
					safeSendError(request, response, 502, "Internal target not found: " + target);
					return;
				}
				ServletContext targetCtx = request.getServletContext().getContext(targetPath);
				if (targetCtx == null) {
					safeSendError(request, response, 404, "Internal target webapp not deployed: " + targetPath);
					return;
				}
				String rest = stripMappingPrefix(matchedUri, request.getRequestURI());
				if (rest.isEmpty()) {
					rest = "/";
				}
				// Directory requests: resolve the target webapp's welcome file
				// ourselves. Tomcat only performs welcome-file lookup on the
				// initial REQUEST dispatch, not on FORWARD, so without this the
				// forwarded "/" would serve a raw directory listing (or 404).
				String dispatchPath = rest;
				if (dispatchPath.endsWith("/")) {
					String welcome = resolveWelcomeFile(targetCtx, dispatchPath);
					if (welcome != null) {
						dispatchPath = welcome;
					}
				}
				// Rewrite the request path so the target context's servlet
				// resolves the mapped (prefix-stripped) path instead of the
				// original URI (Tomcat keeps the original URI on cross-context
				// forward, which would look for /default_a/test/ inside the
				// /default_a webapp).
				final String fRest = dispatchPath;
				final String fTargetPath = targetPath;
				// Rewrites the request to the target webapp's coordinates so the
				// cross-context forward resolves inside the target context.
				HttpServletRequest rewritten = new HttpServletRequestWrapper(request) {
					@Override
					public String getRequestURI() {
						return fTargetPath + fRest;
					}

					@Override
					public String getContextPath() {
						return fTargetPath;
					}

					@Override
					public String getServletPath() {
						return fRest;
					}

					@Override
					public String getPathInfo() {
						return null;
					}
				};
				RequestDispatcher rd = targetCtx.getRequestDispatcher(dispatchPath);
				if (rd == null) {
					safeSendError(request, response, 404, "Internal target resource not found: " + targetPath + rest);
					return;
				}
				rd.forward(rewritten, response);
				long spend = System.currentTimeMillis() - begin;
				ServerLog.writeWebLog(domain, port, request.getRequestURI(), "response", System.currentTimeMillis(), request.getQueryString(), ServerLog.getHeaders(request), String.format("spend=%s;buferSize=%s;contentType=%s", Long.valueOf(spend), Integer.valueOf(response.getBufferSize()), response.getContentType()),request.getRemoteAddr());
				return;
			}

			String forwardUrl = buildForwardUrl(target, matchedUri, request);
			byte[] bodyBytes;
			// B11 fix: cap the request body so an unbounded upload cannot exhaust
			// the heap (readAllBytes() was unbounded). Chunked requests without a
			// Content-Length are detected by reading max+1 bytes.
			int maxBodyBytes = 10 * 1024 * 1024;
			try (InputStream is = request.getInputStream()) {
				if (request.getContentLengthLong() > maxBodyBytes) {
					safeSendError(request, response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Request body too large.");
					return;
				}
				bodyBytes = is.readNBytes(maxBodyBytes + 1);
				if (bodyBytes.length > maxBodyBytes) {
					safeSendError(request, response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "Request body too large.");
					return;
				}
			}
			if (!"Forward".equalsIgnoreCase(mode) && !"Redirect".equalsIgnoreCase(mode)) {
				safeSendError(request, response, 502, "No action");
				return;
			}
			if ("Redirect".equalsIgnoreCase(mode)) {
				response.setStatus(302);
				response.setHeader("Location", forwardUrl);
				return;
			}

			// preRequest hook: it either short-circuits with a stub response, or asks
			// for the outbound request to be rewritten (query / body / headers). The
			// rewrites are applied here so buildForwardRequest() below sees the final
			// values instead of the client's originals.
			boolean shortCircuited = false;
			Map<String, String> headerOverride = null;
			Map<?, ?> hookResult = callPreRequest(domainCp, request, response, domain, port, bodyBytes);
			if (hookResult != null) {
				RequestRewrite rewrite = parseRequestRewrite(hookResult);
				if (hasResponsePayload(hookResult) || rewrite.isEmpty()) {
					if (!rewrite.isEmpty()) {
						log.warn("preRequest returned both a response and request rewrites for {} {} - "
								+ "the response wins, rewrites ignored", domain, request.getRequestURI());
					}
					writePreRequestResponse(hookResult, response, domain, request);
					shortCircuited = true;
				} else {
					forwardUrl = applyQueryRewrite(forwardUrl, rewrite);
					if (rewrite.body != null) {
						bodyBytes = rewrite.body;
					}
					headerOverride = rewrite.headers;
				}
			}
			if (!shortCircuited) {
				HttpRequest.Builder builder = buildForwardRequest(domainCp, request, forwardUrl, bodyBytes,
						headerOverride);
				forwardRequest(domainCp, request, response, builder, domain, port);
			}
			long spend = System.currentTimeMillis() - begin;
			ServerLog.writeWebLog(domain, port, request.getRequestURI(), "response", System.currentTimeMillis(), request.getQueryString(), ServerLog.getHeaders(request), String.format("spend=%s;buferSize=%s;contentType=%s", Long.valueOf(spend), Integer.valueOf(response.getBufferSize()), response.getContentType()),request.getRemoteAddr());
		} catch (InterruptedException e) {
			log.error("Forward interrupted: {}:{}{} remote={}",
					domain, port, request.getRequestURI(), request.getRemoteAddr());
			long spend2 = System.currentTimeMillis() - begin;
			ServerLog.writeWebLog(domain, port, request.getRequestURI(), "error", System.currentTimeMillis(), request.getQueryString(), ServerLog.getHeaders(request), String.format("spend=%s;buferSize=%s;contentType=%s", Long.valueOf(spend2), Integer.valueOf(response.getBufferSize()), response.getContentType()),request.getRemoteAddr());
			Thread.currentThread().interrupt();
			safeSendError(request, response, 502, "Proxy interrupted.");
		} catch (Exception e2) {
			// Client abort (HTTP/2 RST, broken pipe, connection reset) while
			// writing the response: there is no one left to receive an error
			// page. Log at debug only so CI logs stay clean.
			if (isClientAbort(e2)) {
				log.debug("Client aborted request: {}", e2.getMessage());
				return;
			}
			String reason = e2.getClass().getSimpleName();
			if (e2.getMessage() != null && !e2.getMessage().isEmpty()) {
				reason += ": " + e2.getMessage();
			}
			log.error("Forward failed: {}:{}{} remote={} reason={}",
					domain, port, request.getRequestURI(), request.getRemoteAddr(), reason);
			long spend3 = System.currentTimeMillis() - begin;
			ServerLog.writeWebLog(domain, port, request.getRequestURI(), "error", System.currentTimeMillis(), request.getQueryString(), ServerLog.getHeaders(request), String.format("spend=%s;buferSize=%s;contentType=%s", Long.valueOf(spend3), Integer.valueOf(response.getBufferSize()), response.getContentType()),request.getRemoteAddr());
			safeSendError(request, response, 502, "Server Error.");
		} finally {
			// B2 fix: always return the console taken by putConsoleParams() on
			// every code path (no mapping / target blank / internal / redirect /
			// forward / exception). freed() is idempotent — it no-ops when this
			// thread holds no console — so it is also safe to call again after
			// applyDomainScript() already freed via getDomainParams().
			TomcatScriptConsole.freed();
		}
	}

	/** Puts the request context into the pooled console before a domain script runs. */
	private void putConsoleParams(HttpServletRequest request, HttpServletResponse response) throws Exception {
		Map<String, Object> consoleParams = new HashMap<String, Object>();
		consoleParams.put("request", request);
		consoleParams.put("response", response);
		consoleParams.put("proxy", this);
		TomcatScriptConsole.put(consoleParams);
	}

	/**
	 * Runs the optional {@code DomainMapping.preRequest()} hook on the way out to
	 * the backend.
	 * <p>
	 * The hook returns {@code null} to continue normal proxying. A returned
	 * {@code Map} carries either a stub response — {@code {status:int,
	 * headers:{name:value}, body:string|byte[]}}, written straight to the client
	 * with the upstream call skipped — or a set of outbound request rewrites
	 * ({@code query}, {@code requestBody}, {@code requestHeaders}) applied before
	 * forwarding. When a map carries both, the response keys win and the rewrites
	 * are ignored (logged at WARN). Note the asymmetry: {@code body} is the
	 * <em>response</em> body, {@code requestBody} is the outbound request body.
	 *
	 * @param bodyBytes the client body already drained from the request; exposed
	 *                  to the hook as {@code requestBody} so the script can inspect
	 *                  (and then replace) the payload
	 * @return the hook result as a {@code Map}, or {@code null} when the hook is
	 *         disabled, missing, or returned nothing usable
	 */
	private Map<?, ?> callPreRequest(ConfigProperties domainCp, HttpServletRequest request,
			HttpServletResponse response, String domain, String port, byte[] bodyBytes) throws Exception {
		if (!domainCp.getBoolean("scriptEnable", true)) {
			return null;
		}
		if (!domainCp.containsKey("scriptFile")) {
			return null;
		}
		// Re-establish console context — applyDomainScript() -> getDomainParams()
		// already freed() the console, so request/response context is gone.
		Map<String, Object> hookParams = new HashMap<String, Object>();
		hookParams.put("request", request);
		hookParams.put("response", response);
		hookParams.put("proxy", this);
		hookParams.put("requestBody", bodyBytes);
		TomcatScriptConsole.put(hookParams);

		Object result = TomcatScriptConsole.getRequestPreHook(domainCp.getString("scriptFile", null));
		if (result == null) {
			return null;
		}
		if (TomcatScriptConsole.getEngineName().equalsIgnoreCase("graalvm.js")) {
			Object unwrapped = ((org.graalvm.polyglot.Value) result).as(Object.class);
			if (unwrapped == null) {
				return null;
			}
			if (!(unwrapped instanceof Map)) {
				log.warn("preRequest returned non-Map: {}", unwrapped.getClass());
				return null;
			}
			return (Map<?, ?>) unwrapped;
		}
		if (!(result instanceof Map)) {
			log.warn("preRequest returned non-Map: {}", result.getClass());
			return null;
		}
		return (Map<?, ?>) result;
	}

	/** {@code true} when the hook result carries a stub response (status/headers/body). */
	private static boolean hasResponsePayload(Map<?, ?> resultMap) {
		return resultMap.containsKey("status") || resultMap.containsKey("headers")
				|| resultMap.containsKey("body");
	}

	/**
	 * Outbound request rewrites requested by {@code preRequest()}. Every field is
	 * optional: "unset" means the client value is forwarded untouched.
	 */
	private static final class RequestRewrite {
		/** {@code true} when {@code query} was supplied; an empty/null value drops it. */
		private boolean hasQuery;
		private String query;
		/** Replacement body; {@code null} keeps the client body. */
		private byte[] body;
		/** Case-insensitive header overrides; a {@code null} value removes the header. */
		private Map<String, String> headers;

		private boolean isEmpty() {
			return !hasQuery && body == null && (headers == null || headers.isEmpty());
		}
	}

	/**
	 * Extracts the outbound rewrites from a {@code preRequest()} result map.
	 * Unknown keys are ignored so a script can mix rewrites with its own metadata.
	 */
	private RequestRewrite parseRequestRewrite(Map<?, ?> resultMap) {
		RequestRewrite rewrite = new RequestRewrite();
		if (resultMap.containsKey("query")) {
			rewrite.hasQuery = true;
			Object query = resultMap.get("query");
			rewrite.query = (query == null) ? null : String.valueOf(query);
		}
		if (resultMap.containsKey("requestBody")) {
			Object body = resultMap.get("requestBody");
			if (body == null) {
				rewrite.body = new byte[0];
			} else if (body instanceof byte[]) {
				rewrite.body = (byte[]) body;
			} else {
				rewrite.body = String.valueOf(body).getBytes(java.nio.charset.StandardCharsets.UTF_8);
			}
		}
		Object headersObj = resultMap.get("requestHeaders");
		if (headersObj instanceof Map) {
			Map<String, String> overrides = new LinkedHashMap<String, String>();
			((Map<?, ?>) headersObj).forEach((k, v) -> {
				if (k != null) {
					overrides.put(String.valueOf(k).toLowerCase(Locale.ROOT), (v == null) ? null : String.valueOf(v));
				}
			});
			rewrite.headers = overrides;
		}
		return rewrite;
	}

	/** Replaces the query string of {@code forwardUrl}; an empty rewrite drops it. */
	private static String applyQueryRewrite(String forwardUrl, RequestRewrite rewrite) {
		if (!rewrite.hasQuery) {
			return forwardUrl;
		}
		int question = forwardUrl.indexOf('?');
		String base = (question >= 0) ? forwardUrl.substring(0, question) : forwardUrl;
		String query = (rewrite.query == null) ? "" : rewrite.query.trim();
		if (query.startsWith("?")) {
			query = query.substring(1);
		}
		return query.isEmpty() ? base : base + "?" + query;
	}

	/** Writes a {@code preRequest()} stub response (status, headers, body) to the client. */
	private void writePreRequestResponse(Map<?, ?> resultMap, HttpServletResponse response, String domain,
			HttpServletRequest request) throws IOException {
		int status = 200;
		Object statusObj = resultMap.get("status");
		if (statusObj instanceof Number) {
			status = ((Number) statusObj).intValue();
		} else if (statusObj != null) {
			try { status = Integer.parseInt(String.valueOf(statusObj)); } catch (Exception ignore) {}
		}
		response.setStatus(status);

		Object headersObj = resultMap.get("headers");
		if (headersObj instanceof Map) {
			((Map<?, ?>) headersObj).forEach((k, v) -> {
				if (k != null && v != null) {
					response.setHeader(String.valueOf(k), String.valueOf(v));
				}
			});
		}

		Object bodyObj = resultMap.get("body");
		if (bodyObj != null) {
			byte[] bodyBytes;
			if (bodyObj instanceof byte[]) {
				bodyBytes = (byte[]) bodyObj;
			} else {
				bodyBytes = String.valueOf(bodyObj).getBytes(java.nio.charset.StandardCharsets.UTF_8);
			}
			response.setContentLength(bodyBytes.length);
			response.getOutputStream().write(bodyBytes);
			response.getOutputStream().flush();
		}
		log.debug("preRequest short-circuited {} {} -> status={}, body={} bytes",
				domain, request.getRequestURI(), status,
				bodyObj == null ? 0 : (bodyObj instanceof byte[] ? ((byte[]) bodyObj).length : String.valueOf(bodyObj).length()));
	}

	private ConfigProperties resolveDomainConfig(HttpServletRequest request, HttpServletResponse response)
			throws IOException {
		String domain = request.getServerName();
		String port = request.getLocalPort() + "";
		String requestPath = request.getRequestURI();
		// 1) Longest-prefix match against the uri-specific mappings, then
		// 2) fall back to the blank-uri (catch-all) domain:port mapping.
		String uri = matchUri(domain, port, requestPath);
		ConfigProperties domainCp = null;
		if (uri != null) {
			domainCp = (ConfigProperties) Cache.get(domainUriKey(domain, port, uri));
		}
		if (domainCp == null) {
			domainCp = (ConfigProperties) Cache.get(domainPortKey(domain, port));
		}
		if (domainCp == null) {
			// No mapping: let the filter chain serve the request from the local
			// webapp instead of answering 502.
			return null;
		}
		return domainCp;
	}

	/** Evaluates the domain's {@code getParams()} script and merges its config into the mapping. */
	private void applyDomainScript(ConfigProperties domainCp, String domain, String port) throws Exception {
		if (!domainCp.getBoolean("scriptEnable", true)) {
			return;
		}
		Object domainParams = null;
		if (domainCp.containsKey("scriptFile")) {
			domainParams = TomcatScriptConsole.getDomainParams(domainCp.getString("scriptFile", null));
		} 
		// else {
		// 	domainParams = TomcatScriptConsole.getDomainParams(domain, port);
		// }
		if (domainParams == null) {
			return;
		}
		log.debug("domainParams: {}", domainParams);
		log.debug("domainParams class: {}", domainParams.getClass());
		if (TomcatScriptConsole.getEngineName().equalsIgnoreCase("graalvm.js")) {
			Map domainParamsMap = ((org.graalvm.polyglot.Value) domainParams).as(Map.class);
			domainCp.putAllAndReturnSelf(domainParamsMap);
		} else {
			Map domainParamsMap = (Map) domainParams;
			domainCp.putAllAndReturnSelf(domainParamsMap);
		}
		log.debug("Updated domainCp: {}", domainCp);
	}

	/**
	 * Build the upstream URL for a proxied request.
	 * <p>
	 * uri mapping semantics: the matched mapping prefix ({@code mappingUri}, e.g.
	 * "/test_default") is stripped from the request path and the remainder is
	 * appended to the target base. Example:
	 * 
	 * <pre>
	 * mapping  (127.0.0.1:8080, uri=/test_default, target=https://127.0.0.1/default)
	 * request  GET /test_default/foo?a=1
	 * result   https://127.0.0.1/default/foo?a=1
	 * </pre>
	 * 
	 * A blank/absent uri (catch-all mapping) leaves the request path untouched.
	 */
	/**
	 * Builds the absolute forward URL for a mapping: rewrites the request path
	 * relative to the mapping {@code uri} prefix and the target path.
	 */
	private String buildForwardUrl(String target, String mappingUri, HttpServletRequest request) {
		String base = target.endsWith("/") ? target.substring(0, target.length() - 1) : target;
		String path = request.getRequestURI();
		if (path == null || path.isEmpty()) {
			path = "/";
		}
		if (mappingUri != null && !mappingUri.isEmpty()) {
			String prefix = uriDisplay(mappingUri);
			if (path.startsWith(prefix)) {
				path = path.substring(prefix.length());
			}
		}
		if (path.isEmpty()) {
			path = "/";
		}
		StringBuilder sb = new StringBuilder(base).append(path);
		if (request.getQueryString() != null) {
			sb.append('?').append(request.getQueryString());
		}
		return sb.toString();
	}

	/** Path portion of a target URL (null-safe). */
	private static String targetPathOf(String target) {
		String targetPath;
		try {
			targetPath = URI.create(target).getPath();
		} catch (IllegalArgumentException e) {
			return null;
		}
		if (targetPath == null || targetPath.isEmpty()) {
			return null;
		}
		if (!targetPath.startsWith("/")) {
			targetPath = "/" + targetPath;
		}
		if (targetPath.endsWith("/") && targetPath.length() > 1) {
			targetPath = targetPath.substring(0, targetPath.length() - 1);
		}
		return targetPath;
	}

	/** Removes the mapping URI prefix from the request path when it matches. */
	private static String stripMappingPrefix(String mappingUri, String path) {
		if (path == null || path.isEmpty()) {
			path = "/";
		}
		if (mappingUri != null && !mappingUri.isEmpty()) {
			String prefix = uriDisplay(mappingUri);
			if (path.startsWith(prefix)) {
				path = path.substring(prefix.length());
			}
		}
		return path.isEmpty() ? "/" : path;
	}

	/** Common welcome-file names, in Tomcat's default precedence. */
	private static final String[] WELCOME_CANDIDATES = { "index.html", "index.htm", "index.jsp", "default.htm",
			"default.html" };

	/** Resolves a welcome file (index.html etc.) for a directory path. */
	private static String resolveWelcomeFile(ServletContext ctx, String dirPath) {
		if (dirPath == null || dirPath.isEmpty()) {
			dirPath = "/";
		}
		if (!dirPath.endsWith("/")) {
			dirPath = dirPath + "/";
		}
		for (String name : WELCOME_CANDIDATES) {
			String path = dirPath + name;
			try {
				if (ctx.getResource(path) != null) {
					return path;
				}
			} catch (java.net.MalformedURLException e) {
				// Malformed path — try the next candidate.
			}
		}
		return null;
	}

	/**
	 * Builds the outbound request: URL, timeout, body and a copy of the client
	 * headers minus the hop-by-hop ones.
	 *
	 * @param headerOverride case-insensitive header overrides from
	 *                       {@code preRequest()}; a {@code null} value removes the
	 *                       header, any other value replaces it. Overridden names
	 *                       are skipped in the copy loop and applied once at the
	 *                       end, so a header the client sent twice ends up single
	 *                       valued.
	 */
	private HttpRequest.Builder buildForwardRequest(ConfigProperties domainCp, HttpServletRequest request,
			String forwardUrl, byte[] bodyBytes, Map<String, String> headerOverride) {
		// Whole-request timeout (connect + waiting for response headers). Configurable
		// globally (DomainProxy.proxyRequestTimeout) and overridable per domain (requestTimeout).
		long defaultRequestTimeoutMs = config.getMilliSeconds("DomainProxy.proxyRequestTimeout", 30000L);
		long requestTimeoutMs = domainCp.getMilliSeconds("requestTimeout", defaultRequestTimeoutMs);
		HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(forwardUrl))
				.timeout(Duration.ofMillis(requestTimeoutMs)).method(request.getMethod(), bodyBytes.length == 0
						? HttpRequest.BodyPublishers.noBody()
						: HttpRequest.BodyPublishers.ofByteArray(bodyBytes));
		request.getHeaderNames().asIterator().forEachRemaining(headerName -> {
			String lowerName = headerName.toLowerCase(Locale.ROOT);
			if (REQUEST_HOP_BY_HOP.contains(lowerName)) {
				return;
			}
			// Overridden names are applied once, after the copy loop.
			if (headerOverride != null && headerOverride.containsKey(lowerName)) {
				return;
			}
			List<String> values = Collections.list(request.getHeaders(headerName));
			for (String v : values) {
				builder.header(headerName, v);
			}
		});
		if (headerOverride != null) {
			headerOverride.forEach((name, value) -> {
				if (value == null) {
					return;   // null = drop the header
				}
				try {
					builder.header(name, value);
				} catch (IllegalArgumentException e) {
					// The JDK rejects a few restricted names (Host, Connection …);
					// a bad script value must not fail the whole request.
					log.warn("preRequest requestHeaders rejected '{}': {}", name, e.getMessage());
				}
			});
		}
		return builder;
	}

	private void forwardRequest(ConfigProperties domainCp, HttpServletRequest request, HttpServletResponse response,
			HttpRequest.Builder builder, String domain, String port) throws Exception {
		if (domainCp.getBoolean("forwardedHeader", true)) {
			builder.header("X-Forwarded-For", request.getRemoteAddr());
			builder.header("X-Forwarded-Host", request.getServerName());
			builder.header("X-Forwarded-Proto", request.getScheme());
		}

		Map<String, Object> forwardedHeaders = domainCp.getMap("forwardedHeaders");
		if (forwardedHeaders != null) {
			forwardedHeaders.forEach((name, value) -> {
				log.debug("forwardedHeader: {} -> {}", name, value);
				builder.header(name, value + "");
			});
		}

		long defaultConnectTimeoutMs = config.getMilliSeconds("DomainProxy.proxyConnectTimeout", 60000L);
		long connectTimeoutMs = domainCp.getMilliSeconds("connectTimeout", defaultConnectTimeoutMs);

		HttpResponse<InputStream> backendResponse = getHttpClient(connectTimeoutMs).send(builder.build(),
				HttpResponse.BodyHandlers.ofInputStream());

		response.setStatus(backendResponse.statusCode());

		backendResponse.headers().map().forEach((name, values) -> {
			if (RESPONSE_HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
				return;
			}
			for (String value : values) {
				response.addHeader(name, value);
			}
		});

		Map<String, Object> customResponseHeaders = domainCp.getMap("responseHeaders");
		if (customResponseHeaders != null) {
			customResponseHeaders.forEach((name, value) -> {
				log.debug("ResponseHeader: {} -> {}", name, value);
				response.addHeader(name, value + "");
			});
		}

		boolean filterEnable = domainCp.getBoolean("filterEnable", false);
		boolean scriptEnable = domainCp.getBoolean("scriptEnable", true);

		try (InputStream backendStream = backendResponse.body();
				OutputStream clientStream = response.getOutputStream()) {
			if (filterEnable && scriptEnable) {
				Map<String, Object> responseParams = new HashMap<String, Object>();
				responseParams.put("request", request);
				responseParams.put("response", response);
				responseParams.put("backendResponse", backendResponse);
				responseParams.put("proxy", this);
				responseParams.put("backendStream", backendStream);
				responseParams.put("clientStream", clientStream);
				TomcatScriptConsole.put(responseParams);
				Object result = null;
				if (domainCp.containsKey("scriptFile")) {
					result = TomcatScriptConsole.getResponseFilter(domainCp.getString("scriptFile", null));
				} else {
					result = TomcatScriptConsole.getResponseFilter(domain, port);
				}
				byte[] responseBytes = null;
				if (result != null) {
					if (TomcatScriptConsole.getEngineName().equalsIgnoreCase("graalvm.js")) {
						responseBytes = ((org.graalvm.polyglot.Value) result).as(byte[].class);
					} else {
						responseBytes = (byte[]) result;
					}
				}
				if (responseBytes == null) {
					backendStream.transferTo(clientStream);
				} else {
					clientStream.write(responseBytes);
					clientStream.flush();
				}
			} else {
				backendStream.transferTo(clientStream);
			}
		}
	}
	/** Sends an HTTP error without leaking stack traces to the client. */
    private void safeSendError(HttpServletRequest request, HttpServletResponse response, int code, String msg) throws IOException {
        if (!response.isCommitted()) {
            boolean errorRedirectEnable = config.getBoolean("errorRedirectEnable", false).booleanValue();
            if (errorRedirectEnable) {
                // B16 fix: never crash the request path on a mis-configured
                // errorRedirectUrl (a template without %s, or with a foreign
                // format spec, used to throw IllegalFormatConversionException).
                String errorRedirectTpl = config.getString("errorRedirectUrl", "http://errorRedirectUrl/{ErrorCode}.html");
                String errorRedirectUrl;
				StringBuffer requestUrl;
                try {
					requestUrl = request.getRequestURL().append(request.getQueryString() != null ? "?" + request.getQueryString() : "");
					errorRedirectUrl = errorRedirectTpl.replaceAll("\\{ErrorCode\\}", code + "").replaceAll("\\{RequestUrl\\}", requestUrl.toString());
                } catch (IllegalFormatException ife) {
                    log.error(ife.getMessage(), ife);
					errorRedirectUrl = errorRedirectTpl.replaceAll("\\{ErrorCode\\}", code + "").replaceAll("\\{RequestUrl\\}", "");
                }
                response.setStatus(302);
                response.setHeader("Location", errorRedirectUrl);
                return;
            }
            response.sendError(code, msg);
            return;
        }
        this.log.warn("Response already committed, cannot send error: {} {}", new Object[]{Integer.valueOf(code), msg});
    }

	/** Whether the throwable is a client abort (harmless, not logged as error). */
    private static boolean isClientAbort(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof ClientAbortException) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(Locale.ROOT);
                if (m.contains("broken pipe") || m.contains("connection reset")
                        || m.contains("not writable") || m.contains("closed_rst")
                        || m.contains("stream is in state")) {
                    return true;
                }
            }
        }
        return false;
    }

	/** Reusable {@link HttpClient} for a given connect timeout (cached per timeout). */
    private HttpClient getHttpClient(long connectTimeoutMs) {
        // Guard against non-positive timeouts (Duration.ofMillis(0) throws on build).
        long timeout = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_PROXY_CONNECT_TIMEOUT_MS;
        return HTTP_CLIENTS.computeIfAbsent(Long.valueOf(timeout), ms -> HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(ms))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build());
    }

	/** Management API: creates a catch-all mapping for a domain:port from a script file. */
    public static Map<String, Object> setDomainMapping(String domain, String port, String scriptFile) {
		Map<String,Object> resMap = new HashMap<>();
        if (CommonTools.isBlank(domain)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'domain' is required.");
			return resMap;
        }
        if (CommonTools.isBlank(port)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'port' is required.");
			return resMap;
        }
        if (CommonTools.isBlank(scriptFile)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'scriptFile' is required.");
			return resMap;
        }
        if (!CommonTools.isBlank(scriptFile)) {
			if(!new File(CommonTools.normalizePath(scriptFile)).exists()){
				resMap.put("code",0);
				resMap.put("msg",String.format("The file '%s' does not exist.",scriptFile));
				return resMap;
			}
        }		
        Map<String, Object> params = new HashMap<>();
        params.put("scriptEnable", true);
		params.put("scriptFile", scriptFile);
        return setDomainMapping(domain, port, params);
    }

	/** Management API: creates a catch-all mapping for a domain:port with default params. */
    public static Map<String, Object> setDomainMapping(String domain, String port) {
        Map<String, Object> params = new HashMap<>();
        params.put("scriptEnable", true);
        return setDomainMapping(domain, port, params);
    }

	/** Management API: creates a catch-all mapping from a params map (mode/target/...). */
	public static Map<String, Object> setDomainMapping(String domain, String port, Map<String, Object> params) {
		return setDomainMapping(domain, port, "", params);
	}

	/**
	 * Management API: creates/updates a uri-prefix mapping
	 * ({@code domain:port/uri → target}). Blank uri = catch-all.
	 */
	public static Map<String, Object> setDomainMapping(String domain, String port, String uri, Map<String, Object> params) {
		Map<String,Object> resMap = new HashMap<>();
		if (CommonTools.isBlank(domain)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'domain' is null.");
			return resMap;
		}
		if (CommonTools.isBlank(port)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'port' is null.");
			return resMap;
		}
		uri = normalizeUri(uri);
		// mode=internal performs an in-JVM forward to a local webapp; the
		// proxy filter script (scriptEnable) only applies to outbound proxy
		// traffic (Forward/Redirect), so the combination is invalid.
		String mode = params != null ? String.valueOf(params.get("mode")) : null;
		if ("internal".equalsIgnoreCase(mode) && params != null && params.containsKey("scriptEnable")
				&& Boolean.parseBoolean(String.valueOf(params.get("scriptEnable")))) {
			resMap.put("code", 0);
			resMap.put("msg",
					"mode=internal does not support scriptEnable: the filter script only applies to proxy (Forward/Redirect) traffic.");
			return resMap;
		}
		ConfigProperties cp = new ConfigProperties();
		if (params != null) {
			cp.putAll(params);
		}
		String domainPort = String.format("%s:%s", domain, port);
		try {
			if(getDomainMappingParam(domain, port, uri) == null){
				createDomainMappingParam(domain, port, uri, params);
				resMap.put("code",1);
				resMap.put("msg",String.format("DomainMapping %s%s created.", domainPort, uriDisplay(uri)));
			}else{
				updateDomainMappingParam(domain, port, uri, params);
				resMap.put("code",1);
				resMap.put("msg",String.format("DomainMapping %s%s updated.", domainPort, uriDisplay(uri)));
			}
			if (uri.isEmpty()) {
				Cache.set(domainPortKey(domain, port), cp);
				unregisterUri(domain, port, "");
			} else {
				Cache.set(domainUriKey(domain, port, uri), cp);
				registerUri(domain, port, uri);
			}
			return resMap;
		} catch (Exception e) {
			LoggerFactory.getLogger(DomainProxy.class).warn("DomainMapping {} config failed.", domainPort);
			resMap.put("code", -1);
			resMap.put("msg", "Failed to configure DomainMapping.");
			return resMap;
		}
	}

	/** Management API: removes the catch-all mapping of a domain:port. */
    public static Map<String, Object> removeDomainMapping(String domain, String port) {
        return removeDomainMapping(domain, port, "");
    }

	/** Management API: removes the uri-prefix mapping of a domain:port:uri. */
    public static Map<String, Object> removeDomainMapping(String domain, String port, String uri) {
        Map<String, Object> resMap = new HashMap<>();
        if (CommonTools.isBlank(domain)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'domain' is required.");
			return resMap;
        }
        if (CommonTools.isBlank(port)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'port' is required.");
			return resMap;
        }		
		try{
			uri = normalizeUri(uri);
			removeDomainMappingParam(domain, port, uri);
			String domainPort = String.format("%s:%s", domain, port);
			if (uri.isEmpty()) {
				Cache.remove(domainPortKey(domain, port));
				// Dropping the catch-all invalidates every uri-specific mapping too.
				URI_PREFIX_REGISTRY.remove(String.format("%s:%s", domain, port));
				// B8 fix: also soft-delete the uri-specific DB rows so the removal
				// survives a restart (previously they resurrected on load).
				removeAllDomainMappingParams(domain, port);
			} else {
				Cache.remove(domainUriKey(domain, port, uri));
				unregisterUri(domain, port, uri);
			}
			resMap.put("code",1);
			resMap.put("msg", String.format("DomainMapping %s%s removed.", domainPort, uriDisplay(uri)));
			return resMap;
		}catch(Exception e){
			Logger lg = LoggerFactory.getLogger(DomainProxy.class);
			lg.warn(e.getMessage(), e);
			resMap.put("code", -1);
			resMap.put("msg", "Failed to remove DomainMapping.");
			return resMap;
		}
    }

    /** Legacy 2-arg form: queries the blank-uri (catch-all) mapping. */
	/** Management API: reads the catch-all mapping of a domain:port (cached). */
    public static Map<String, Object> queryDomainMapping(String domain, String port) {
        return queryDomainMapping(domain, port, "");
    }

	/** Management API: reads a uri-prefix mapping (cached). */
    public static Map<String, Object> queryDomainMapping(String domain, String port, String uri) {
        Map<String, Object> resMap = new HashMap<>();
        if (CommonTools.isBlank(domain)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'domain' is required.");
			return resMap;
        }
        if (CommonTools.isBlank(port)) {
			resMap.put("code",0);
			resMap.put("msg","The param 'port' is required.");
			return resMap;
        }
        try {
            uri = normalizeUri(uri);
            Map<String, Object> result = getDomainMappingParam(domain, port, uri);
            if (result == null) {
                resMap.put("code",0);
                resMap.put("msg",String.format("The DomainMapping %s:%s%s does not exist.", domain, port, uriDisplay(uri)));
            } else {
                String msg = "";
                msg += String.format("Id: %s", result.get("id")) + System.lineSeparator();
                msg += String.format("Domain: %s", result.get("domain")) + System.lineSeparator();
                msg += String.format("Port: %s", result.get("port")) + System.lineSeparator();
                msg += String.format("Uri: %s", result.get("uri")) + System.lineSeparator();
                msg += String.format("ParamValue: %s", result.get("param_value")) + System.lineSeparator();
                msg += String.format("CreatedAt: %s", result.get("created_at")) + System.lineSeparator();
                msg += String.format("UpdatedAt: %s", result.get("updated_at")) + System.lineSeparator();
                resMap.put("code",1);
                resMap.put("msg",msg);
            }
            return resMap;
        } catch (Exception e) {
            LoggerFactory.getLogger(DomainProxy.class).warn(e.getMessage(), e);
            resMap.put("code", -1);
            resMap.put("msg", String.format("Failed to query DomainMapping %s:%s%s.", domain, port, uriDisplay(uri)));
            return resMap;
        }
    }

	/** Management API: lists every mapping (all domains). */
    public static Map<String, Object> queryDomainMappings() {
        Map<String, Object> resMap = new HashMap<>();
        try {
            List<Map<String, Object>> list = getDomainMappingParams();
            int size = list.size();
            if (size == 0) {
                resMap.put("code",0);
                resMap.put("msg","No domain_mapping_param records found.");
                return resMap;
            }
            String msg = "";
            for (int i = 0; i < size; i++) {
                Map item = list.get(i);
                msg += String.format("%s) %s:%s%s", i + 1, item.get("domain"), item.get("port"),
                        uriDisplay((String) item.get("uri"))) + System.lineSeparator();
            }
            resMap.put("code",1);
            resMap.put("msg",msg);
            return resMap;
        } catch (Exception e) {
            LoggerFactory.getLogger(DomainProxy.class).warn(e.getMessage(), e);
            resMap.put("code", -1);
            resMap.put("msg", "Failed to query DomainMappings.");
            return resMap;
        }
    }

	/** All non-deleted mappings from {@code domain_mapping_param}. */
    private static List<Map<String, Object>> getDomainMappingParams() throws Exception {
        CacheDriverExecutor cde = null;
        String sql = "SELECT * FROM domain_mapping_param WHERE deleted = :deleted ORDER BY created_at ASC";
        try {
            Connection conn = Db.getConnection();
            Map<String, Object> params = new HashMap<String, Object>();
            params.put("deleted", false);
            cde = new CacheDriverExecutor(conn);
            return cde.find(sql, params);
        } finally {
            Db.closeQuietly(cde);
        }
    }

	/** Loads the mapping row for domain:port:uri (blank uri = catch-all). */
    private static Map<String, Object> getDomainMappingParam(String domain, String port, String uri) throws Exception {
        CacheDriverExecutor cde = null;
        String sql = "SELECT * FROM domain_mapping_param WHERE domain = :domain AND port = :port AND uri = :uri AND deleted = :deleted";
        try {
            Connection conn = Db.getConnection();
            Map<String, Object> params = new HashMap<String, Object>();
            params.put("domain", domain);
            params.put("port", port);
            params.put("uri", uri);
            params.put("deleted", false);
            cde = new CacheDriverExecutor(conn);
            return cde.first(sql, params);
        } finally {
            Db.closeQuietly(cde);
        }
    }	

    // C12 fix: serialise create/update so two racing setDomainMapping calls
    // cannot both pass the "does it exist" check and write duplicate rows.
	/** Inserts a mapping row; returns {@code false} when the row already exists. */
    private static synchronized boolean createDomainMappingParam(String domain, String port, String uri, Map<String, Object> domainParams) throws Exception {
		// B21 fix: validate at the persistence layer too, so any direct caller
		// (test, future refactor) fails fast with a clear message instead of
		// NPE-ing on .toLowerCase() or Json.format(null). The public
		// setDomainMapping already checks these; private methods must be
		// self-protecting.
		if (CommonTools.isBlank(domain)) throw new IllegalArgumentException("domain is required");
		if (CommonTools.isBlank(port)) throw new IllegalArgumentException("port is required");
		if (domainParams == null) throw new IllegalArgumentException("domainParams is required");
		Map<String,Object> domainMappingParam = getDomainMappingParam(domain, port, uri);
		
		if(domainMappingParam != null) throw new Exception(String.format("The domain params %s:%s%s already exists.", domain, port, uriDisplay(uri))); 

        CacheDriverExecutor cde = null;
        String sql = "INSERT INTO domain_mapping_param (id,domain,port,uri,param_value,created_at,updated_at,deleted_at,deleted) VALUES (:id,:domain,:port,:uri,:param_value,:created_at,:updated_at,:deleted_at,:deleted)";
        try {
			String domainParamsJson = Json.format(domainParams);
            Connection conn = Db.getConnection();
			Timestamp currentTime = new Clock().getSqlTimestamp();
            Map<String, Object> params = new HashMap<String, Object>();
			params.put("id", CommonTools.generateId(16));
            params.put("domain", domain);
            params.put("port", port);
			params.put("uri", uri);
			params.put("param_value", domainParamsJson);
			params.put("created_at", currentTime);
			params.put("updated_at", currentTime);
			params.put("deleted_at", null);
            params.put("deleted", false);
            cde = new CacheDriverExecutor(conn);
            return cde.execute(sql, params) > 0;
        } finally {
            Db.closeQuietly(cde);
        }
    }

    // C12 fix: serialise create/update (see createDomainMappingParam).
	/** Updates an existing mapping row; returns {@code false} when absent. */
    private static synchronized boolean updateDomainMappingParam(String domain, String port, String uri, Map<String, Object> domainParams) throws Exception {
		// B21 fix: see createDomainMappingParam.
		if (CommonTools.isBlank(domain)) throw new IllegalArgumentException("domain is required");
		if (CommonTools.isBlank(port)) throw new IllegalArgumentException("port is required");
		if (domainParams == null) throw new IllegalArgumentException("domainParams is required");
		Map<String,Object> domainMappingParam = getDomainMappingParam(domain, port, uri);
		
		if(domainMappingParam == null) throw new Exception(String.format("The domain params %s:%s%s does not exist.", domain, port, uriDisplay(uri)));

        CacheDriverExecutor cde = null;
        String sql = "UPDATE domain_mapping_param SET param_value = :param_value,updated_at = :updated_at WHERE id = :id";
        try {
			String domainParamsJson = Json.format(domainParams);
            Connection conn = Db.getConnection();
			Timestamp currentTime = new Clock().getSqlTimestamp();
            Map<String, Object> params = new HashMap<String, Object>();
			params.put("id", domainMappingParam.get("id"));
			params.put("param_value", domainParamsJson);
			params.put("updated_at", currentTime);
            cde = new CacheDriverExecutor(conn);
            return cde.execute(sql, params) > 0;
        } finally {
            Db.closeQuietly(cde);
        }
    }	

	/** Soft-deletes every mapping row of a domain:port. */
    private static boolean removeAllDomainMappingParams(String domain, String port) throws Exception {
        CacheDriverExecutor cde = null;
        String sql = "UPDATE domain_mapping_param SET deleted_at = :deleted_at, deleted = :deleted"
                + " WHERE domain = :domain AND port = :port AND uri <> '' AND deleted = false";
        try {
            Connection conn = Db.getConnection();
            Timestamp currentTime = new Clock().getSqlTimestamp();
            Map<String, Object> params = new HashMap<String, Object>();
            params.put("domain", domain);
            params.put("port", port);
            params.put("deleted_at", currentTime);
            params.put("deleted", true);
            cde = new CacheDriverExecutor(conn);
            return cde.execute(sql, params) > 0;
        } finally {
            Db.closeQuietly(cde);
        }
    }

	/** Soft-deletes the mapping row for domain:port:uri (blank uri = catch-all). */
    private static boolean removeDomainMappingParam(String domain, String port, String uri) throws Exception {
		Map<String,Object> domainMappingParam = getDomainMappingParam(domain, port, uri);
		
		if(domainMappingParam == null) throw new Exception(String.format("The domain params %s:%s%s does not exist.", domain, port, uriDisplay(uri)));

        CacheDriverExecutor cde = null;
        String sql = "UPDATE domain_mapping_param SET deleted_at = :deleted_at,deleted = :deleted WHERE id = :id";
        try {
            Connection conn = Db.getConnection();
			Timestamp currentTime = new Clock().getSqlTimestamp();
            Map<String, Object> params = new HashMap<String, Object>();
			params.put("id", domainMappingParam.get("id"));
			params.put("deleted_at", currentTime);
			params.put("deleted", true);
            cde = new CacheDriverExecutor(conn);
            return cde.execute(sql, params) > 0;
        } finally {
            Db.closeQuietly(cde);
        }
    }		

}
