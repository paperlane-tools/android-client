(function () {
  "use strict";

  if (window.__YZJ_ANDROID_SHIM__) return;
  window.__YZJ_ANDROID_SHIM__ = true;

  var pending = {};
  var seq = 0;

  function native() {
    return window.YzjNative || null;
  }

  function log(level, text) {
    try {
      var n = native();
      if (n && n.log) n.log(level, String(text));
    } catch (e) { /* ignore */ }
  }

  window.__yzjXhrDone = function (id, status, text, headers) {
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    try {
      if (p.onload) p.onload({
        status: Number(status),
        responseText: text || "",
        responseHeaders: headers || "",
        finalUrl: p.url
      });
    } catch (e) {
      log("error", "onload failed: " + e);
    }
  };

  window.__yzjXhrBinaryDone = function (id, status, base64, mime, headers) {
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    try {
      var raw = atob(base64 || "");
      var bytes = new Uint8Array(raw.length);
      for (var i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
      var type = mime || "application/octet-stream";
      var response = String(p.responseType || "").toLowerCase() === "arraybuffer"
        ? bytes.buffer
        : new Blob([bytes], { type: type });
      if (p.onload) p.onload({
        status: Number(status),
        response: response,
        responseText: "",
        responseHeaders: headers || "",
        finalUrl: p.url
      });
    } catch (e) {
      log("error", "binary onload failed: " + e);
      if (p.onerror) p.onerror({ error: String(e) });
    }
  };

  window.__yzjXhrFail = function (id, message) {
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    var isTimeout = /timeout|timed out/i.test(String(message));
    try {
      if (isTimeout && p.ontimeout) p.ontimeout({ error: message });
      else if (p.onerror) p.onerror({ error: message });
    } catch (e) {
      log("error", "onerror failed: " + e);
    }
  };

  window.YzjBank = {
    storage: "sqlite",
    lookup: function (keys, imageHash, questionNo) {
      var n = native();
      if (!n || !n.bankLookup) return null;
      var raw = n.bankLookup(JSON.stringify(keys || []), imageHash || "", Number(questionNo) || 0);
      if (!raw) return null;
      var hit = JSON.parse(raw);
      return hit && hit.entry ? Object.assign({}, hit.entry.legacy || {}, hit.entry, {
        key: hit.matchedKey || hit.entry.key,
        a: hit.entry.answer,
        near: hit.distance
      }) : null;
    },
    put: function (entry) {
      var n = native();
      return !!(n && n.bankPut && n.bankPut(JSON.stringify(entry || {})));
    },
    delete: function (key) {
      var n = native();
      return !!(n && n.bankDelete && n.bankDelete(String(key || "")));
    },
    count: function () {
      var n = native();
      return n && n.bankCount ? Number(n.bankCount()) || 0 : 0;
    },
    exportAll: function () {
      var n = native();
      if (!n || !n.bankExport) return [];
      var raw = JSON.parse(n.bankExport() || "{}");
      return Array.isArray(raw.entries) ? raw.entries : [];
    },
    exportNotes: function () {
      var n = native();
      if (!n || !n.bankExport) return [];
      var raw = JSON.parse(n.bankExport() || "{}");
      return Array.isArray(raw.notes) ? raw.notes : [];
    },
    merge: function (entries) {
      var n = native();
      if (!n || !n.bankMerge) return null;
      return JSON.parse(n.bankMerge(JSON.stringify(entries || [])) || "{}");
    },
    stats: function () {
      var n = native();
      if (!n || !n.bankStats) return {};
      return JSON.parse(n.bankStats() || "{}");
    },
    recent: function (limit) {
      var n = native();
      if (!n || !n.bankRecent) return [];
      return JSON.parse(n.bankRecent(Number(limit) || 30) || "[]");
    },
    putNotes: function (notes) {
      var n = native();
      return n && n.bankPutNotes ? Number(n.bankPutNotes(JSON.stringify(notes || []))) || 0 : 0;
    },
    clear: function () {
      var n = native();
      return !!(n && n.bankClear && n.bankClear());
    }
  };

  function licenseCall(method, args) {
    var n = native();
    if (!n || typeof n[method] !== "function") {
      return { ok: true, enabled: false, code: "", message: "" };
    }
    try {
      var raw = n[method].apply(n, args || []);
      var value = JSON.parse(String(raw || "{}"));
      value.enabled = true;
      return value;
    } catch (e) {
      return {
        ok: false,
        enabled: true,
        code: "cdk-502",
        reason: "shim-exception",
        message: "授权桥接失败：" + String(e && e.message || e)
      };
    }
  }

  window.YzjLicense = {
    enabled: !!(native() && native().licenseReserveTask),
    status: function () {
      return licenseCall("licenseStatus", []);
    },
    activate: function (code) {
      return licenseCall("licenseActivate", [String(code || "")]);
    },
    reserveTask: function (taskKey, taskType) {
      return licenseCall("licenseReserveTask", [String(taskKey || ""), String(taskType || "")]);
    },
    completeTask: function (taskKey) {
      return licenseCall("licenseCompleteTask", [String(taskKey || "")]);
    },
    releaseTask: function (taskKey) {
      return licenseCall("licenseReleaseTask", [String(taskKey || "")]);
    },
    heartbeat: function () {
      return licenseCall("licenseHeartbeat", []);
    }
  };

  window.GM_getValue = function (k, dflt) {
    try {
      var n = native();
      var raw = n && n.getValue ? n.getValue(String(k)) : null;
      if (raw === null || raw === undefined) return dflt;
      try { return JSON.parse(raw); } catch (e) { return raw; }
    } catch (e) {
      return dflt;
    }
  };

  window.GM_setValue = function (k, v) {
    try {
      var n = native();
      if (n && n.setValue) n.setValue(String(k), JSON.stringify(v === undefined ? null : v));
    } catch (e) { /* ignore */ }
  };

  window.GM_setClipboard = function (text) {
    try {
      var n = native();
      if (n && n.setClipboard) n.setClipboard(String(text));
    } catch (e) { /* ignore */ }
  };

  window.GM_xmlhttpRequest = function (opts) {
    opts = opts || {};
    var id = "x" + (++seq) + "_" + Date.now();
    pending[id] = opts;
    var headers = opts.headers || {};
    try {
      var n = native();
      var responseType = String(opts.responseType || "").toLowerCase();
      var binary = responseType === "blob" || responseType === "arraybuffer";
      if (!n || (binary ? !n.xhrBinary : !n.xhr)) {
        throw new Error(binary ? "native binary bridge missing" : "native bridge missing");
      }
      var method = String(opts.method || "GET");
      var url = String(opts.url || "");
      var data = opts.data === undefined || opts.data === null ? null : String(opts.data);
      var timeout = Number(opts.timeout || 30000);
      if (binary) n.xhrBinary(id, method, url, JSON.stringify(headers), data, timeout);
      else n.xhr(id, method, url, JSON.stringify(headers), data, timeout);
    } catch (e) {
      setTimeout(function () { window.__yzjXhrFail(id, String(e)); }, 0);
    }
    return {
      abort: function () {
        try {
          var n2 = native();
          if (n2 && n2.abortXhr) n2.abortXhr(id);
        } catch (e) { /* ignore */ }
        var p = pending[id];
        if (p) {
          delete pending[id];
          try { if (p.onabort) p.onabort({}); } catch (e) { /* ignore */ }
        }
      }
    };
  };

  window.addEventListener("error", function (e) {
    log("page-error", (e && e.message ? e.message : "unknown")
      + " @ " + (e && e.filename ? e.filename : "") + ":" + (e && e.lineno ? e.lineno : "?"));
  });

  window.addEventListener("unhandledrejection", function (e) {
    log("page-rejection", String((e && e.reason) || "unknown"));
  });

  // WebView does not download blob:/data: URLs from <a download>.
  // The userscripts use that for log export and CSV export, so capture the
  // click and persist the text through the native bridge.
  document.addEventListener("click", function (ev) {
    var a = ev.target && ev.target.closest ? ev.target.closest("a[download]") : null;
    if (!a) return;
    var href = a.href || "";
    if (href.indexOf("blob:") !== 0 && href.indexOf("data:") !== 0) return;
    ev.preventDefault();
    ev.stopPropagation();
    fetch(href).then(function (r) { return r.text(); }).then(function (text) {
      var n = native();
      if (n && n.saveText) n.saveText(a.download || "yzj-export.txt", text);
      else log("error", "native saveText missing");
    }).catch(function (e) {
      log("error", "export save failed: " + e);
    });
  }, true);

  log("info", "GM shim ready, slot=" + (window.__YZJ_SLOT === undefined ? "?" : window.__YZJ_SLOT));
})();
