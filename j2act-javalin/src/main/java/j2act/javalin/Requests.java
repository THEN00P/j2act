package j2act.javalin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import io.javalin.http.Context;

import j2act.Exchange;

/** What the adapter reads of a request the same way everywhere. */
final class Requests {

  private Requests() {
  }

  /** The path below the context path, as the client sent it (not decoded), as j2act's routes see it. */
  static String path(Context ctx) {
    HttpServletRequest request = ctx.req();
    return request.getRequestURI().substring(request.getContextPath().length());
  }

  /** The request as the identity function sees it; replayed before each event (ADR 0004). */
  static Exchange exchange(Context ctx) {
    HttpServletRequest request = ctx.req();
    Map<String, String> cookies = new LinkedHashMap<>();
    if (request.getCookies() != null) {
      for (Cookie cookie : request.getCookies()) {
        cookies.putIfAbsent(cookie.getName(), cookie.getValue());
      }
    }
    Map<String, List<String>> headers = new LinkedHashMap<>();
    for (String name : Collections.list(request.getHeaderNames())) {
      headers.put(name, Collections.list(request.getHeaders(name)));
    }
    // String ones only, such as a before-handler's CSP nonce: the snapshot lives as long as the page.
    Map<String, String> attributes = new LinkedHashMap<>();
    for (String name : Collections.list(request.getAttributeNames())) {
      if (request.getAttribute(name) instanceof String) {
        attributes.put(name, (String) request.getAttribute(name));
      }
    }
    return Exchange.of(cookies, headers, attributes);
  }

  /** A Set-Cookie value j2act made, marked Secure on HTTPS. */
  static String cookie(Context ctx, String cookie) {
    return ctx.req().isSecure() ? cookie + "; Secure" : cookie;
  }
}
