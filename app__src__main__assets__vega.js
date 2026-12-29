// Vega Providers Runtime for UHD Stream
// Manifest: https://cdn.jsdelivr.net/gh/gtastand937-cmyk/vega-providers@main/manifest.json
(function (global) {
  "use strict";

  const MANIFEST_URL = "https://cdn.jsdelivr.net/gh/gtastand937-cmyk/vega-providers@main/manifest.json";
  const DIST_BASE = "https://cdn.jsdelivr.net/gh/gtastand937-cmyk/vega-providers@main/dist/";
  const URLS_JSON = "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/urls.json"; // upstream: freshest site domains
  const URLS_OWN = "https://cdn.jsdelivr.net/gh/gtastand937-cmyk/vega-providers@main/urls.json";
  const URLS_FALLBACK = "https://himanshu8443.github.io/providers/modflix.json";
  const DEFAULT_ENABLED_FALLBACK = ["vega", "autoEmbed", "hdhub4u", "4khdhub", "mod"];
  const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

  const commonHeaders = {
    "User-Agent": UA,
    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,application/json,*/*;q=0.8",
    "Accept-Language": "en-US,en;q=0.9"
  };

  function lsGet(k, fb) {
    try {
      const v = localStorage.getItem(k);
      return v == null ? fb : JSON.parse(v);
    } catch (_) {
      return fb;
    }
  }
  function lsSet(k, v) {
    try {
      localStorage.setItem(k, JSON.stringify(v));
      return true;
    } catch (_) {
      return false;
    }
  }

  // ---- Native HTTP bridge (Android.httpRequestEx -> Android.httpRequest -> fetch) ----
  const EX_CB = {};
  let EX_ID = 1000000; // keeps ids apart from index.html's own native requests
  global.__natEx = function (id, status, b64, headersJson, finalUrl) {
    const fn = EX_CB[id];
    delete EX_CB[id];
    if (fn) fn(status, b64, headersJson, finalUrl);
  };

  function b64ToBytes(b64) {
    if (!b64) return new Uint8Array(0);
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function decodeUtf8(bytes) {
    try {
      return new TextDecoder("utf-8", { fatal: false }).decode(bytes);
    } catch (_) {
      let s = "";
      for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      return s;
    }
  }

  function vegaHttp(method, url, headers, body, followRedirects, timeoutMs) {
    const verb = String(method || "GET").toUpperCase();
    const hdrs = Object.assign({}, headers || {});
    const bodyStr = body == null ? "" : (typeof body === "string" ? body : JSON.stringify(body));
    const follow = followRedirects !== false;
    const ms = Number(timeoutMs) > 0 ? Number(timeoutMs) : 20000;

    if (global.Android && typeof global.Android.httpRequestEx === "function") {
      return new Promise((resolve, reject) => {
        const id = ++EX_ID;
        const timer = setTimeout(() => {
          delete EX_CB[id];
          reject(new Error("Request timed out (" + verb + " " + url + ")"));
        }, ms + 5000);
        EX_CB[id] = (status, b64, headersJson, finalUrl) => {
          clearTimeout(timer);
          const bytes = b64ToBytes(b64);
          let respHeaders = {};
          try { respHeaders = JSON.parse(headersJson || "{}"); } catch (_) {}
          resolve({
            status: Number(status) || 0,
            bytes,
            text: decodeUtf8(bytes),
            headers: respHeaders,
            finalUrl: finalUrl || url
          });
        };
        try {
          global.Android.httpRequestEx(id, verb, String(url), JSON.stringify(hdrs), bodyStr, follow);
        } catch (e) {
          clearTimeout(timer);
          delete EX_CB[id];
          reject(e);
        }
      });
    }

    if (global.Android && typeof global.Android.httpRequest === "function" && typeof global.NP === "object") {
      return new Promise((resolve, reject) => {
        const id = ++global.NID;
        const timer = setTimeout(() => {
          delete global.NP[id];
          reject(new Error("Request timed out (" + verb + " " + url + ")"));
        }, ms + 5000);
        global.NP[id] = (status, b64) => {
          clearTimeout(timer);
          const bytes = b64ToBytes(b64);
          resolve({
            status: Number(status) || 0,
            bytes,
            text: decodeUtf8(bytes),
            headers: {},
            finalUrl: url
          });
        };
        try {
          global.Android.httpRequest(id, verb, String(url), JSON.stringify(hdrs), bodyStr);
        } catch (e) {
          clearTimeout(timer);
          delete global.NP[id];
          reject(e);
        }
      });
    }

    return fetch(url, {
      method: verb,
      headers: hdrs,
      body: (verb !== "GET" && verb !== "HEAD" && bodyStr) ? bodyStr : undefined,
      redirect: follow ? "follow" : "manual"
    }).then(async res => {
      const buf = new Uint8Array(await res.arrayBuffer());
      const rh = {};
      res.headers.forEach((v, k) => { rh[k.toLowerCase()] = v; });
      return {
        status: res.status,
        bytes: buf,
        text: decodeUtf8(buf),
        headers: rh,
        finalUrl: res.url || url
      };
    });
  }

  // ---- Axios shim ----
  function buildUrlWithParams(url, params) {
    if (!params) return url;
    try {
      const u = new URL(url);
      if (params instanceof URLSearchParams) {
        params.forEach((v, k) => u.searchParams.append(k, v));
      } else if (typeof params === "object") {
        Object.keys(params).forEach(k => {
          if (params[k] !== undefined && params[k] !== null) u.searchParams.set(k, String(params[k]));
        });
      }
      return u.toString();
    } catch (_) {
      return url;
    }
  }

  function makeAxios(defaults) {
    const baseCfg = defaults || {};
    async function request(cfgOrUrl, maybeCfg) {
      let cfg = typeof cfgOrUrl === "string" ? Object.assign({}, maybeCfg || {}, { url: cfgOrUrl }) : Object.assign({}, cfgOrUrl || {});
      cfg = Object.assign({}, baseCfg, cfg);
      const method = String(cfg.method || "GET").toUpperCase();
      let url = String(cfg.url || "");
      if (cfg.baseURL && !/^https?:\/\//i.test(url)) {
        url = cfg.baseURL.replace(/\/+$/, "") + "/" + url.replace(/^\/+/, "");
      }
      url = buildUrlWithParams(url, cfg.params);
      const headers = Object.assign({}, commonHeaders, baseCfg.headers || {}, cfg.headers || {});
      let body = cfg.data !== undefined ? cfg.data : cfg.body;
      if (body && typeof body === "object" && !(typeof URLSearchParams !== "undefined" && body instanceof URLSearchParams) && typeof body !== "string") {
        const ct = Object.keys(headers).find(k => k.toLowerCase() === "content-type");
        if (ct && /form-urlencoded/i.test(headers[ct])) {
          body = new URLSearchParams(body).toString();
        } else {
          if (!ct) headers["Content-Type"] = "application/json";
          body = JSON.stringify(body);
        }
      } else if (typeof URLSearchParams !== "undefined" && body instanceof URLSearchParams) {
        const ct = Object.keys(headers).find(k => k.toLowerCase() === "content-type");
        if (!ct) headers["Content-Type"] = "application/x-www-form-urlencoded";
        body = body.toString();
      }
      const follow = cfg.maxRedirects === 0 ? false : true;
      const res = await vegaHttp(method, url, headers, body, follow, cfg.timeout || 20000);
      const validate = typeof cfg.validateStatus === "function" ? cfg.validateStatus : (s => s >= 200 && s < 300);
      let data = res.text;
      if (cfg.responseType === "arraybuffer") {
        data = res.bytes.buffer;
      } else if (cfg.responseType !== "text") {
        const trimmed = (res.text || "").trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
          try { data = JSON.parse(trimmed); } catch (_) {}
        }
      }
      const axRes = {
        data,
        status: res.status,
        statusText: String(res.status),
        headers: res.headers || {},
        config: cfg,
        request: { res: { responseUrl: res.finalUrl || url }, responseURL: res.finalUrl || url }
      };
      if (!validate(res.status)) {
        const err = new Error("Request failed with status code " + res.status);
        err.response = axRes;
        err.status = res.status;
        err.isAxiosError = true;
        throw err;
      }
      return axRes;
    }
    request.request = request;
    request.get = (url, cfg) => request(Object.assign({}, cfg || {}, { method: "GET", url }));
    request.head = (url, cfg) => request(Object.assign({}, cfg || {}, { method: "HEAD", url }));
    request.delete = (url, cfg) => request(Object.assign({}, cfg || {}, { method: "DELETE", url }));
    request.post = (url, data, cfg) => request(Object.assign({}, cfg || {}, { method: "POST", url, data }));
    request.put = (url, data, cfg) => request(Object.assign({}, cfg || {}, { method: "PUT", url, data }));
    request.patch = (url, data, cfg) => request(Object.assign({}, cfg || {}, { method: "PATCH", url, data }));
    request.create = (defs) => makeAxios(defs);
    request.isAxiosError = (e) => !!(e && e.isAxiosError);
    request.defaults = { headers: { common: Object.assign({}, commonHeaders) } };
    return request;
  }
  const axios = makeAxios();

  // ---- Cheerio shim using native DOMParser ----
  function safeQsa(root, sel) {
    if (!root || !sel) return [];
    const s = String(sel).trim();
    if (!s) return [];
    try {
      return Array.from(root.querySelectorAll(s));
    } catch (_) {
      // Handle basic jQuery/cheerio pseudo-selectors like :contains("..."), :first, :last, :eq(n)
      const containsMatch = s.match(/^(.*?):contains\((['"]?)(.*?)\2\)(.*)$/i);
      if (containsMatch) {
        const base = containsMatch[1].trim() || "*";
        const needle = containsMatch[3].toLowerCase();
        const rest = containsMatch[4].trim();
        const cand = safeQsa(root, base).filter(el => (el.textContent || "").toLowerCase().includes(needle));
        if (!rest) return cand;
        const out = [];
        cand.forEach(el => out.push(...safeQsa(el, rest)));
        return out;
      }
      const eqMatch = s.match(/^(.*?):eq\((\d+)\)(.*)$/i);
      if (eqMatch) {
        const base = safeQsa(root, eqMatch[1].trim() || "*");
        const el = base[Number(eqMatch[2])];
        if (!el) return [];
        return eqMatch[3].trim() ? safeQsa(el, eqMatch[3].trim()) : [el];
      }
      if (/:first\b/i.test(s)) {
        const base = safeQsa(root, s.replace(/:first\b/ig, "").trim() || "*");
        return base.length ? [base[0]] : [];
      }
      if (/:last\b/i.test(s)) {
        const base = safeQsa(root, s.replace(/:last\b/ig, "").trim() || "*");
        return base.length ? [base[base.length - 1]] : [];
      }
      return [];
    }
  }

  function makeCheerio(html) {
    const parser = new DOMParser();
    const doc = parser.parseFromString(String(html || ""), "text/html");

    function wrap(nodes) {
      const arr = Array.isArray(nodes) ? nodes.filter(Boolean) : (nodes ? [nodes] : []);
      const obj = {
        length: arr.length,
        cheerio: "[cheerio object]",
        get(i) { return i === undefined ? arr.slice() : arr[i < 0 ? arr.length + i : i]; },
        toArray() { return arr.slice(); },
        eq(i) { const idx = i < 0 ? arr.length + i : i; return wrap(arr[idx] ? [arr[idx]] : []); },
        first() { return wrap(arr.length ? [arr[0]] : []); },
        last() { return wrap(arr.length ? [arr[arr.length - 1]] : []); },
        slice(a, b) { return wrap(arr.slice(a, b)); },
        each(fn) {
          for (let i = 0; i < arr.length; i++) {
            if (fn.call(arr[i], i, arr[i]) === false) break;
          }
          return obj;
        },
        map(fn) {
          const out = [];
          for (let i = 0; i < arr.length; i++) {
            const v = fn.call(arr[i], i, arr[i]);
            if (v !== undefined && v !== null) out.push(v);
          }
          return wrap(out);
        },
        find(sel) {
          const out = [];
          const seen = new Set();
          for (const el of arr) {
            if (typeof el.querySelectorAll !== "function") continue;
            for (const m of safeQsa(el, sel)) {
              if (!seen.has(m)) { seen.add(m); out.push(m); }
            }
          }
          return wrap(out);
        },
        filter(selOrFn) {
          if (typeof selOrFn === "function") {
            return wrap(arr.filter((el, i) => selOrFn.call(el, i, el)));
          }
          return wrap(arr.filter(el => {
            try { return el.matches && el.matches(selOrFn); } catch (_) { return false; }
          }));
        },
        not(selOrFn) {
          if (typeof selOrFn === "function") {
            return wrap(arr.filter((el, i) => !selOrFn.call(el, i, el)));
          }
          return wrap(arr.filter(el => {
            try { return !(el.matches && el.matches(selOrFn)); } catch (_) { return true; }
          }));
        },
        is(sel) {
          return arr.some(el => {
            try { return el.matches && el.matches(sel); } catch (_) { return false; }
          });
        },
        children(sel) {
          const out = [];
          for (const el of arr) {
            for (const c of Array.from(el.children || [])) {
              if (!sel) out.push(c);
              else { try { if (c.matches(sel)) out.push(c); } catch (_) {} }
            }
          }
          return wrap(out);
        },
        parent(sel) {
          const out = [];
          for (const el of arr) {
            const p = el.parentElement;
            if (p && (!sel || (p.matches && p.matches(sel))) && !out.includes(p)) out.push(p);
          }
          return wrap(out);
        },
        parents(sel) {
          const out = [];
          for (const el of arr) {
            let p = el.parentElement;
            while (p) {
              if ((!sel || (p.matches && p.matches(sel))) && !out.includes(p)) out.push(p);
              p = p.parentElement;
            }
          }
          return wrap(out);
        },
        closest(sel) {
          const out = [];
          for (const el of arr) {
            const c = el.closest ? el.closest(sel) : null;
            if (c && !out.includes(c)) out.push(c);
          }
          return wrap(out);
        },
        next(sel) {
          const out = [];
          for (const el of arr) {
            const n = el.nextElementSibling;
            if (n && (!sel || (n.matches && n.matches(sel)))) out.push(n);
          }
          return wrap(out);
        },
        prev(sel) {
          const out = [];
          for (const el of arr) {
            const p = el.previousElementSibling;
            if (p && (!sel || (p.matches && p.matches(sel)))) out.push(p);
          }
          return wrap(out);
        },
        siblings(sel) {
          const out = [];
          for (const el of arr) {
            if (!el.parentElement) continue;
            for (const c of Array.from(el.parentElement.children)) {
              if (c !== el && (!sel || (c.matches && c.matches(sel))) && !out.includes(c)) out.push(c);
            }
          }
          return wrap(out);
        },
        contents() {
          const out = [];
          for (const el of arr) out.push(...Array.from(el.childNodes || []));
          return wrap(out);
        },
        text(val) {
          if (val !== undefined) {
            arr.forEach(el => { el.textContent = String(val); });
            return obj;
          }
          return arr.map(el => el.textContent || "").join("");
        },
        html(val) {
          if (val !== undefined) {
            arr.forEach(el => { if ("innerHTML" in el) el.innerHTML = String(val); });
            return obj;
          }
          return arr[0] && "innerHTML" in arr[0] ? arr[0].innerHTML : null;
        },
        attr(name, val) {
          if (val !== undefined) {
            arr.forEach(el => { if (el.setAttribute) el.setAttribute(name, String(val)); });
            return obj;
          }
          if (!arr[0] || !arr[0].getAttribute) return undefined;
          const v = arr[0].getAttribute(name);
          return v === null ? undefined : v;
        },
        prop(name) {
          return arr[0] ? arr[0][name] : undefined;
        },
        data(name) {
          if (!arr[0] || !arr[0].getAttribute) return undefined;
          if (!name) return arr[0].dataset || {};
          const v = arr[0].getAttribute("data-" + name);
          return v === null ? undefined : v;
        },
        val() {
          return arr[0] && "value" in arr[0] ? arr[0].value : undefined;
        },
        hasClass(cls) {
          return arr.some(el => el.classList && el.classList.contains(cls));
        },
        clone() {
          return wrap(arr.map(el => el.cloneNode(true)));
        },
        remove() {
          arr.forEach(el => { if (el.parentNode) el.parentNode.removeChild(el); });
          return obj;
        },
        append(content) {
          arr.forEach(el => {
            if (typeof content === "string") el.insertAdjacentHTML("beforeend", content);
          });
          return obj;
        },
        [Symbol.iterator]() {
          let idx = 0;
          return { next: () => idx < arr.length ? { value: arr[idx++], done: false } : { done: true } };
        }
      };
      for (let i = 0; i < arr.length; i++) obj[i] = arr[i];
      return obj;
    }

    function $(selector, context) {
      if (!selector) return wrap([]);
      if (typeof selector === "object") {
        if (selector.cheerio) return selector;
        if (Array.isArray(selector)) return wrap(selector);
        return wrap([selector]);
      }
      const s = String(selector).trim();
      if (s.startsWith("<")) {
        const tmp = doc.createElement("div");
        tmp.innerHTML = s;
        return wrap(Array.from(tmp.childNodes));
      }
      if (context) {
        const ctx = $(context);
        return ctx.find(s);
      }
      return wrap(safeQsa(doc, s));
    }

    $.html = (el) => {
      if (el) {
        const w = $(el);
        return w[0] && w[0].outerHTML ? w[0].outerHTML : w.text();
      }
      return doc.documentElement ? doc.documentElement.outerHTML : "";
    };
    $.text = (el) => $(el).text();
    $.root = () => wrap([doc.documentElement || doc.body]);
    return $;
  }

  const cheerio = {
    load(html) {
      return makeCheerio(html);
    }
  };

  // ---- Minimal CryptoJS-compatible shim (Utf8, Base64, Hex, MD5, AES-CBC/ECB) ----
  const CryptoJS = (function () {
    function WordArray(words, sigBytes) {
      this.words = words || [];
      this.sigBytes = sigBytes !== undefined ? sigBytes : this.words.length * 4;
    }
    WordArray.prototype.toString = function (encoder) {
      return (encoder || Hex).stringify(this);
    };
    WordArray.prototype.concat = function (wa) {
      const a = toBytes(this), b = toBytes(wa);
      const out = new Uint8Array(a.length + b.length);
      out.set(a, 0); out.set(b, a.length);
      return fromBytes(out);
    };

    function fromBytes(bytes) {
      const words = [];
      for (let i = 0; i < bytes.length; i++) {
        words[i >>> 2] = (words[i >>> 2] || 0) | ((bytes[i] & 0xff) << (24 - (i % 4) * 8));
      }
      return new WordArray(words, bytes.length);
    }
    function toBytes(wa) {
      const out = new Uint8Array(wa.sigBytes);
      for (let i = 0; i < wa.sigBytes; i++) {
        out[i] = (wa.words[i >>> 2] >>> (24 - (i % 4) * 8)) & 0xff;
      }
      return out;
    }

    const Hex = {
      stringify(wa) {
        const b = toBytes(wa);
        let s = "";
        for (let i = 0; i < b.length; i++) s += b[i].toString(16).padStart(2, "0");
        return s;
      },
      parse(str) {
        const clean = String(str || "").replace(/\s+/g, "");
        const b = new Uint8Array(clean.length >>> 1);
        for (let i = 0; i < b.length; i++) b[i] = parseInt(clean.substr(i * 2, 2), 16) || 0;
        return fromBytes(b);
      }
    };
    const Utf8 = {
      stringify(wa) { return decodeUtf8(toBytes(wa)); },
      parse(str) { return fromBytes(new TextEncoder().encode(String(str || ""))); }
    };
    const Base64 = {
      stringify(wa) {
        const b = toBytes(wa);
        let bin = "";
        for (let i = 0; i < b.length; i++) bin += String.fromCharCode(b[i]);
        return btoa(bin);
      },
      parse(str) {
        return fromBytes(b64ToBytes(String(str || "").trim()));
      }
    };

    // Pure-JS MD5
    function md5Bytes(data) {
      const k = [
        0xd76aa478,0xe8c7b756,0x242070db,0xc1bdceee,0xf57c0faf,0x4787c62a,0xa8304613,0xfd469501,
        0x698098d8,0x8b44f7af,0xffff5bb1,0x895cd7be,0x6b901122,0xfd987193,0xa679438e,0x49b40821,
        0xf61e2562,0xc040b340,0x265e5a51,0xe9b6c7aa,0xd62f105d,0x02441453,0xd8a1e681,0xe7d3fbc8,
        0x21e1cde6,0xc33707d6,0xf4d50d87,0x455a14ed,0xa9e3e905,0xfcefa3f8,0x676f02d9,0x8d2a4c8a,
        0xfffa3942,0x8771f681,0x6d9d6122,0xfde5380c,0xa4beea44,0x4bdecfa9,0xf6bb4b60,0xbebfbc70,
        0x289b7ec6,0xeaa127fa,0xd4ef3085,0x04881d05,0xd9d4d039,0xe6db99e5,0x1fa27cf8,0xc4ac5665,
        0xf4292244,0x432aff97,0xab9423a7,0xfc93a039,0x655b59c3,0x8f0ccc92,0xffeff47d,0x85845dd1,
        0x6fa87e4f,0xfe2ce6e0,0xa3014314,0x4e0811a1,0xf7537e82,0xbd3af235,0x2ad7d2bb,0xeb86d391
      ];
      const s = [
        7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22,
        5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,
        4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23,
        6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21
      ];
      const bitLen = data.length * 8;
      const padLen = ((data.length + 8) >>> 6) + 1;
      const buf = new Uint8Array(padLen * 64);
      buf.set(data);
      buf[data.length] = 0x80;
      const dv = new DataView(buf.buffer);
      dv.setUint32(buf.length - 8, bitLen >>> 0, true);
      dv.setUint32(buf.length - 4, Math.floor(bitLen / 0x100000000), true);
      let a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
      for (let off = 0; off < buf.length; off += 64) {
        const M = [];
        for (let j = 0; j < 16; j++) M[j] = dv.getUint32(off + j * 4, true);
        let A = a0, B = b0, C = c0, D = d0;
        for (let i = 0; i < 64; i++) {
          let F, g;
          if (i < 16) { F = (B & C) | ((~B) & D); g = i; }
          else if (i < 32) { F = (D & B) | ((~D) & C); g = (5 * i + 1) % 16; }
          else if (i < 48) { F = B ^ C ^ D; g = (3 * i + 5) % 16; }
          else { F = C ^ (B | (~D)); g = (7 * i) % 16; }
          F = (F + A + k[i] + M[g]) >>> 0;
          A = D; D = C; C = B;
          B = (B + ((F << s[i]) | (F >>> (32 - s[i])))) >>> 0;
        }
        a0 = (a0 + A) >>> 0; b0 = (b0 + B) >>> 0; c0 = (c0 + C) >>> 0; d0 = (d0 + D) >>> 0;
      }
      const out = new Uint8Array(16);
      const odv = new DataView(out.buffer);
      odv.setUint32(0, a0, true); odv.setUint32(4, b0, true);
      odv.setUint32(8, c0, true); odv.setUint32(12, d0, true);
      return out;
    }

    function MD5(input) {
      const wa = typeof input === "string" ? Utf8.parse(input) : input;
      return fromBytes(md5Bytes(toBytes(wa)));
    }

    function evpBytesToKey(passBytes, saltBytes, keyLen, ivLen) {
      let d = new Uint8Array(0), prev = new Uint8Array(0);
      while (d.length < keyLen + ivLen) {
        const inp = new Uint8Array(prev.length + passBytes.length + saltBytes.length);
        inp.set(prev, 0); inp.set(passBytes, prev.length); inp.set(saltBytes, prev.length + passBytes.length);
        prev = md5Bytes(inp);
        const next = new Uint8Array(d.length + prev.length);
        next.set(d, 0); next.set(prev, d.length);
        d = next;
      }
      return { key: d.slice(0, keyLen), iv: d.slice(keyLen, keyLen + ivLen) };
    }

    // Minimal AES-128/192/256 CBC/ECB decrypt/encrypt
    const SBOX = new Uint8Array([
      0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
      0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
      0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
      0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
      0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
      0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
      0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
      0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
      0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
      0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
      0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
      0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
      0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
      0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
      0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
      0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
    ]);
    const INV_SBOX = new Uint8Array(256);
    for (let i = 0; i < 256; i++) INV_SBOX[SBOX[i]] = i;
    const RCON = [0x01,0x02,0x04,0x08,0x10,0x20,0x40,0x80,0x1b,0x36];
    function xtime(x) { return ((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff; }
    function gmul(a, b) {
      let p = 0;
      for (let i = 0; i < 8; i++) {
        if (b & 1) p ^= a;
        a = xtime(a); b >>>= 1;
      }
      return p;
    }
    function expandKey(key) {
      const Nk = key.length >>> 2, Nr = Nk + 6, w = new Uint8Array(4 * 4 * (Nr + 1));
      w.set(key);
      let i = Nk;
      while (i < 4 * (Nr + 1)) {
        let t0 = w[(i-1)*4], t1 = w[(i-1)*4+1], t2 = w[(i-1)*4+2], t3 = w[(i-1)*4+3];
        if (i % Nk === 0) {
          const tmp = t0;
          t0 = SBOX[t1] ^ RCON[i / Nk - 1]; t1 = SBOX[t2]; t2 = SBOX[t3]; t3 = SBOX[tmp];
        } else if (Nk > 6 && i % Nk === 4) {
          t0 = SBOX[t0]; t1 = SBOX[t1]; t2 = SBOX[t2]; t3 = SBOX[t3];
        }
        w[i*4] = w[(i-Nk)*4] ^ t0; w[i*4+1] = w[(i-Nk)*4+1] ^ t1;
        w[i*4+2] = w[(i-Nk)*4+2] ^ t2; w[i*4+3] = w[(i-Nk)*4+3] ^ t3;
        i++;
      }
      return { w, Nr };
    }
    function addRoundKey(s, w, r) {
      const off = r * 16;
      for (let i = 0; i < 16; i++) s[i] ^= w[off + i];
    }
    function aesEncryptBlock(inp, exp) {
      const s = new Uint8Array(inp);
      addRoundKey(s, exp.w, 0);
      for (let r = 1; r <= exp.Nr; r++) {
        for (let i = 0; i < 16; i++) s[i] = SBOX[s[i]];
        let t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t;
        t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
        t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t;
        if (r < exp.Nr) {
          for (let c = 0; c < 4; c++) {
            const i = c * 4, a0 = s[i], a1 = s[i+1], a2 = s[i+2], a3 = s[i+3];
            s[i] = gmul(a0,2)^gmul(a1,3)^a2^a3;
            s[i+1] = a0^gmul(a1,2)^gmul(a2,3)^a3;
            s[i+2] = a0^a1^gmul(a2,2)^gmul(a3,3);
            s[i+3] = gmul(a0,3)^a1^a2^gmul(a3,2);
          }
        }
        addRoundKey(s, exp.w, r);
      }
      return s;
    }
    function aesDecryptBlock(inp, exp) {
      const s = new Uint8Array(inp);
      addRoundKey(s, exp.w, exp.Nr);
      for (let r = exp.Nr - 1; r >= 0; r--) {
        let t = s[13]; s[13] = s[9]; s[9] = s[5]; s[5] = s[1]; s[1] = t;
        t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
        t = s[3]; s[3] = s[7]; s[7] = s[11]; s[11] = s[15]; s[15] = t;
        for (let i = 0; i < 16; i++) s[i] = INV_SBOX[s[i]];
        addRoundKey(s, exp.w, r);
        if (r > 0) {
          for (let c = 0; c < 4; c++) {
            const i = c * 4, a0 = s[i], a1 = s[i+1], a2 = s[i+2], a3 = s[i+3];
            s[i] = gmul(a0,14)^gmul(a1,11)^gmul(a2,13)^gmul(a3,9);
            s[i+1] = gmul(a0,9)^gmul(a1,14)^gmul(a2,11)^gmul(a3,13);
            s[i+2] = gmul(a0,13)^gmul(a1,9)^gmul(a2,14)^gmul(a3,11);
            s[i+3] = gmul(a0,11)^gmul(a1,13)^gmul(a2,9)^gmul(a3,14);
          }
        }
      }
      return s;
    }

    const mode = { CBC: "CBC", ECB: "ECB" };
    const pad = { Pkcs7: "Pkcs7", NoPadding: "NoPadding", ZeroPadding: "ZeroPadding" };

    const AES = {
      encrypt(message, keyOrPass, cfg) {
        cfg = cfg || {};
        const msgBytes = toBytes(typeof message === "string" ? Utf8.parse(message) : message);
        let keyBytes, ivBytes, salt = null;
        if (typeof keyOrPass === "string") {
          salt = new Uint8Array(8);
          for (let i = 0; i < 8; i++) salt[i] = Math.floor(Math.random() * 256);
          const derived = evpBytesToKey(toBytes(Utf8.parse(keyOrPass)), salt, 32, 16);
          keyBytes = derived.key; ivBytes = derived.iv;
        } else {
          keyBytes = toBytes(keyOrPass);
          ivBytes = cfg.iv ? toBytes(cfg.iv) : new Uint8Array(16);
        }
        const padLen = cfg.padding === pad.NoPadding ? 0 : (16 - (msgBytes.length % 16));
        const padded = new Uint8Array(msgBytes.length + padLen);
        padded.set(msgBytes);
        if (cfg.padding !== pad.NoPadding) padded.fill(padLen, msgBytes.length);
        const exp = expandKey(keyBytes);
        const out = new Uint8Array(padded.length);
        let prev = ivBytes;
        const isEcb = cfg.mode === mode.ECB;
        for (let off = 0; off < padded.length; off += 16) {
          const blk = padded.slice(off, off + 16);
          if (!isEcb) for (let i = 0; i < 16; i++) blk[i] ^= prev[i];
          const enc = aesEncryptBlock(blk, exp);
          out.set(enc, off);
          prev = enc;
        }
        const ct = fromBytes(out);
        if (salt) {
          const salted = new Uint8Array(16 + out.length);
          salted.set(new TextEncoder().encode("Salted__"), 0);
          salted.set(salt, 8);
          salted.set(out, 16);
          const wrapped = fromBytes(salted);
          return { ciphertext: ct, toString: (f) => (f || Base64).stringify(wrapped) };
        }
        return { ciphertext: ct, toString: (f) => (f || Base64).stringify(ct) };
      },
      decrypt(cipherParams, keyOrPass, cfg) {
        cfg = cfg || {};
        let rawBytes;
        if (typeof cipherParams === "string") rawBytes = b64ToBytes(cipherParams);
        else if (cipherParams && cipherParams.ciphertext) rawBytes = toBytes(cipherParams.ciphertext);
        else rawBytes = toBytes(cipherParams);
        let keyBytes, ivBytes;
        if (typeof keyOrPass === "string") {
          let salt = new Uint8Array(0);
          if (rawBytes.length >= 16 && decodeUtf8(rawBytes.slice(0, 8)) === "Salted__") {
            salt = rawBytes.slice(8, 16);
            rawBytes = rawBytes.slice(16);
          }
          const derived = evpBytesToKey(toBytes(Utf8.parse(keyOrPass)), salt, 32, 16);
          keyBytes = derived.key; ivBytes = derived.iv;
        } else {
          keyBytes = toBytes(keyOrPass);
          ivBytes = cfg.iv ? toBytes(cfg.iv) : new Uint8Array(16);
        }
        const exp = expandKey(keyBytes);
        const out = new Uint8Array(rawBytes.length);
        let prev = ivBytes;
        const isEcb = cfg.mode === mode.ECB;
        for (let off = 0; off < rawBytes.length; off += 16) {
          const blk = rawBytes.slice(off, off + 16);
          const dec = aesDecryptBlock(blk, exp);
          if (!isEcb) for (let i = 0; i < 16; i++) dec[i] ^= prev[i];
          out.set(dec, off);
          prev = blk;
        }
        let end = out.length;
        if (cfg.padding !== pad.NoPadding && cfg.padding !== pad.ZeroPadding && end > 0) {
          const p = out[end - 1];
          if (p > 0 && p <= 16) end -= p;
        }
        return fromBytes(out.slice(0, end));
      }
    };

    return {
      AES,
      MD5,
      enc: { Utf8, Base64, Hex },
      mode,
      pad,
      lib: { WordArray: { create: (w, s) => new WordArray(w, s) } }
    };
  })();

  // ---- Base URLs (urls.json) ----
  let URL_CACHE = null;
  let URL_PROMISE = null;
  async function loadBaseUrls(force) {
    if (!force && URL_CACHE) return URL_CACHE;
    const saved = !force && lsGet("vegaUrls1", null);
    if (saved && saved.ts && Date.now() - saved.ts < 3600000 && saved.data) {
      URL_CACHE = saved.data;
      return URL_CACHE;
    }
    if (URL_PROMISE && !force) return URL_PROMISE;
    URL_PROMISE = (async () => {
      for (const u of [URLS_JSON, URLS_OWN, URLS_FALLBACK]) {
        try {
          const r = await axios.get(u, { timeout: 10000 });
          if (r && r.data && typeof r.data === "object") {
            URL_CACHE = r.data;
            lsSet("vegaUrls1", { ts: Date.now(), data: URL_CACHE });
            return URL_CACHE;
          }
        } catch (_) {}
      }
      return URL_CACHE || (saved && saved.data) || (global.__VEGA_BUNDLE && global.__VEGA_BUNDLE.urls) || {};
    })();
    try {
      return await URL_PROMISE;
    } finally {
      URL_PROMISE = null;
    }
  }

  async function getBaseUrl(providerValue) {
    const urls = await loadBaseUrls(false);
    const entry = urls[providerValue];
    if (!entry) return "";
    return typeof entry === "string" ? entry : (entry.url || "");
  }

  // ---- Common Extractors ----
  async function hubcloudExtracter(link, signal) {
    try {
      const res = await axios.get(link, { headers: commonHeaders, signal });
      const $ = cheerio.load(res.data);
      let nextUrl = $("#download").attr("href") || "";
      if (!nextUrl) {
        const m = String(res.data || "").match(/var\s+url\s*=\s*['"]([^'"]+)['"]/i);
        if (m) nextUrl = m[1];
      }
      if (!nextUrl) return [];
      const res2 = await axios.get(nextUrl, { headers: Object.assign({}, commonHeaders, { Referer: link }), signal });
      const $2 = cheerio.load(res2.data);
      const out = [];
      $2("a[href]").each((_, el) => {
        const href = $2(el).attr("href") || "";
        const txt = $2(el).text().trim();
        if (/^https?:\/\//i.test(href) && (/fsl|pixeldrain|hubcloud|googleusercontent|r2\.dev|cdn|download/i.test(href) || /fsl|direct|10gbps|zipdisk|pixel/i.test(txt))) {
          out.push({ server: txt || "HubCloud", link: href, type: "mp4" });
        }
      });
      return out;
    } catch (_) {
      return [];
    }
  }

  async function gofileExtracter(id) {
    try {
      const acc = await axios.post("https://api.gofile.io/accounts", {});
      const token = acc.data?.data?.token;
      if (!token) return { link: "", token: "" };
      const res = await axios.get(`https://api.gofile.io/contents/${id}?wt=4fd6sg89d7s6`, {
        headers: { Authorization: "Bearer " + token }
      });
      const children = res.data?.data?.children || {};
      const first = Object.values(children)[0];
      return { link: first?.link || "", token };
    } catch (_) {
      return { link: "", token: "" };
    }
  }

  async function gdFlixExtracter(link, signal) {
    try {
      const res = await axios.get(link, { headers: commonHeaders, signal });
      const $ = cheerio.load(res.data);
      const out = [];
      $("a[href]").each((_, el) => {
        const href = $ (el).attr("href") || "";
        const txt = $(el).text().trim();
        if (/^https?:\/\//i.test(href) && /instant|fast|cloud|pixel|gofile|direct/i.test(txt + " " + href)) {
          out.push({ server: txt || "GDFlix", link: href, type: "mp4" });
        }
      });
      return out;
    } catch (_) {
      return [];
    }
  }

  async function superVideoExtractor(data) {
    try {
      const m = String(data || "").match(/sources:\s*\[\s*\{[^}]*file:\s*['"]([^'"]+)['"]/i);
      return m ? m[1] : "";
    } catch (_) {
      return "";
    }
  }

  const extractors = {
    hubcloudExtracter,
    gofileExtracter,
    gdFlixExtracter,
    superVideoExtractor
  };

  const providerContext = {
    axios,
    cheerio,
    getBaseUrl,
    commonHeaders,
    Crypto: CryptoJS,
    extractors,
    toast: () => {}
  };

  // ---- Buffer & CORS-free fetch polyfills for Vega provider modules ----
  const BufferPoly = {
    isBuffer: (b) => b instanceof Uint8Array,
    from(input, enc) {
      let bytes;
      if (input instanceof Uint8Array) bytes = input;
      else if (Array.isArray(input)) bytes = new Uint8Array(input);
      else if (enc === "base64") bytes = b64ToBytes(String(input || ""));
      else if (enc === "hex") {
        const clean = String(input || "").replace(/\s+/g, "");
        bytes = new Uint8Array(clean.length >>> 1);
        for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(clean.substr(i * 2, 2), 16) || 0;
      } else {
        bytes = new TextEncoder().encode(String(input || ""));
      }
      bytes.toString = function (outEnc) {
        if (outEnc === "base64") {
          let bin = "";
          for (let i = 0; i < this.length; i++) bin += String.fromCharCode(this[i]);
          return btoa(bin);
        }
        if (outEnc === "hex") {
          let s = "";
          for (let i = 0; i < this.length; i++) s += this[i].toString(16).padStart(2, "0");
          return s;
        }
        return decodeUtf8(this);
      };
      return bytes;
    }
  };
  const ProcessPoly = { env: {} };

  async function vegaFetch(input, init) {
    const url = typeof input === "string" ? input : (input && input.url ? input.url : String(input));
    if (!/^https?:/i.test(url)) return global.fetch(input, init);
    const opts = init || {};
    const method = (opts.method || "GET").toUpperCase();
    const hdrs = Object.assign({}, commonHeaders, opts.headers || {});
    const res = await vegaHttp(method, url, hdrs, opts.body || "", opts.redirect !== "manual", 20000);
    return {
      ok: res.status >= 200 && res.status < 300,
      status: res.status,
      url: res.finalUrl || url,
      headers: {
        get: (k) => (res.headers && res.headers[String(k || "").toLowerCase()]) || null
      },
      text: async () => res.text,
      json: async () => JSON.parse(res.text),
      arrayBuffer: async () => res.bytes.buffer
    };
  }

  // ---- CommonJS module loader for dist/<provider>/<module>.js ----
  const MOD_CACHE = new Map();
  const MOD_INFLIGHT = new Map();

  function builtinRequire(id) {
    if (id === "axios") return axios;
    if (id === "cheerio") return cheerio;
    if (id === "crypto-js" || id === "crypto") return CryptoJS;
    if (id === "react-native-aes-crypto") return {
      encrypt: async (text, key, iv) => CryptoJS.AES.encrypt(String(text || ""), CryptoJS.enc.Hex.parse(String(key || "")), { iv: CryptoJS.enc.Hex.parse(String(iv || "")) }).toString(),
      decrypt: async (cipher, key, iv) => CryptoJS.AES.decrypt(String(cipher || ""), CryptoJS.enc.Hex.parse(String(key || "")), { iv: CryptoJS.enc.Hex.parse(String(iv || "")) }).toString(CryptoJS.enc.Utf8),
      sha256: async (text) => CryptoJS.MD5(String(text || "")).toString(CryptoJS.enc.Hex)
    };
    if (id === "url") return { URL, URLSearchParams, parse: (u) => { try { return new URL(u); } catch (_) { return {}; } } };
    if (id === "querystring") return {
      stringify: (o) => new URLSearchParams(o || {}).toString(),
      parse: (s) => Object.fromEntries(new URLSearchParams(s || "").entries())
    };
    if (id === "path") return {
      join: (...a) => a.join("/").replace(/\/+/g, "/"),
      basename: (p) => String(p || "").split("/").pop() || ""
    };
    if (/getBaseUrl/i.test(id)) return { getBaseUrl };
    if (/headers/i.test(id)) return { headers: commonHeaders, commonHeaders };
    if (/providerErrors/i.test(id)) return {
      throwProviderError: (msg) => { throw new Error(String(msg || "Provider error")); }
    };
    if (/hubcloud/i.test(id)) return { hubcloudExtracter };
    if (/gdflix/i.test(id)) return { gdFlixExtracter };
    if (/gofile/i.test(id)) return { gofileExtracter };
    if (/supervideo/i.test(id)) return { superVideoExtractor };
    return null;
  }

  function resolveRelPath(baseRel, reqId) {
    const parts = baseRel.split("/").slice(0, -1);
    for (const seg of reqId.split("/")) {
      if (!seg || seg === ".") continue;
      if (seg === "..") parts.pop();
      else parts.push(seg);
    }
    let p = parts.join("/");
    if (!p.endsWith(".js")) p += ".js";
    return p;
  }

  // ---- Persistent IndexedDB cache for installed provider modules ----
  const IDB_NAME = "vega_mod_cache_v1";
  const IDB_STORE = "mods";
  let _idbPromise = null;
  function getModDb() {
    if (_idbPromise) return _idbPromise;
    if (typeof indexedDB === "undefined") return Promise.resolve(null);
    _idbPromise = new Promise((resolve) => {
      try {
        const req = indexedDB.open(IDB_NAME, 1);
        req.onupgradeneeded = () => {
          try { req.result.createObjectStore(IDB_STORE); } catch (_) {}
        };
        req.onsuccess = () => resolve(req.result);
        req.onerror = () => resolve(null);
      } catch (_) { resolve(null); }
    });
    return _idbPromise;
  }
  async function idbGetModule(key) {
    try {
      const db = await getModDb();
      if (!db) return null;
      return await new Promise((resolve) => {
        try {
          const tx = db.transaction(IDB_STORE, "readonly");
          const req = tx.objectStore(IDB_STORE).get(key);
          req.onsuccess = () => resolve(typeof req.result === "string" ? req.result : null);
          req.onerror = () => resolve(null);
        } catch (_) { resolve(null); }
      });
    } catch (_) { return null; }
  }
  async function idbPutModule(key, code) {
    try {
      const db = await getModDb();
      if (!db || typeof code !== "string") return;
      await new Promise((resolve) => {
        try {
          const tx = db.transaction(IDB_STORE, "readwrite");
          tx.objectStore(IDB_STORE).put(code, key);
          tx.oncomplete = () => resolve();
          tx.onerror = () => resolve();
        } catch (_) { resolve(); }
      });
    } catch (_) {}
  }
  function modCacheKey(relPath) {
    // cache key carries the provider version so a manifest update refreshes the stored code
    let ver = "";
    try {
      const val = decodeURIComponent(String(relPath).split("/")[0]);
      const p = getProvider(val);
      ver = p && p.version ? "@" + p.version : "";
    } catch (_) {}
    return relPath + ver;
  }
  // Code that ships inside the app (providers_bundle.js). Used while it matches the manifest version, so every
  // provider works from the first launch and offline; newer versions are downloaded as before.
  function bundledModule(relPath) {
    try {
      const B = global.__VEGA_BUNDLE;
      if (!B || !B.m) return "";
      const val = decodeURIComponent(String(relPath).split("/")[0]);
      const p = getProvider(val);
      if (p && p.version && B.v && B.v[val] !== p.version) return "";
      return B.m[decodeURIComponent(relPath)] || B.m[relPath] || "";
    } catch (_) { return ""; }
  }
  async function fetchAndCacheModuleCode(relPath) {
    const ckey = modCacheKey(relPath);
    const cached = await idbGetModule(ckey);
    if (cached) return cached;
    const bundled = bundledModule(relPath);
    if (bundled) { idbPutModule(ckey, bundled).catch(() => {}); return bundled; }
    // the bundle lists every module this provider version has: a module missing there does not exist, so skip the request
    try {
      const B = global.__VEGA_BUNDLE, val = decodeURIComponent(String(relPath).split("/")[0]), p = getProvider(val);
      if (B && B.v && B.v[val] && p && p.version === B.v[val]) throw new Error("HTTP 404 (module not part of this provider)");
    } catch (e) { if (/HTTP 404/.test(String(e && e.message))) throw e; }
    const url = DIST_BASE + relPath;
    const res = await vegaHttp("GET", url, commonHeaders, "", true, 12000);
    if (res.status < 200 || res.status >= 300 || !res.text) {
      throw new Error(`Module ${relPath} unavailable (HTTP ${res.status})`);
    }
    idbPutModule(ckey, res.text).catch(() => {});
    return res.text;
  }

  async function loadModuleByPath(relPath, visited) {
    if (MOD_CACHE.has(relPath)) return MOD_CACHE.get(relPath);
    if (visited && visited.has(relPath)) return {};
    const nextVisited = new Set(visited || []);
    nextVisited.add(relPath);

    if (MOD_INFLIGHT.has(relPath)) return MOD_INFLIGHT.get(relPath);
    const p = (async () => {
      const url = DIST_BASE + relPath;
      const code = await fetchAndCacheModuleCode(relPath);
      // Pre-load relative require(...) dependencies asynchronously before synchronous execution
      const localDeps = {};
      const reqMatches = [...code.matchAll(/require\s*\(\s*['"]([^'"]+)['"]\s*\)/g)];
      for (const m of reqMatches) {
        const depId = m[1];
        if (depId.startsWith(".")) {
          const depPath = resolveRelPath(relPath, depId);
          try {
            localDeps[depId] = await loadModuleByPath(depPath, nextVisited);
          } catch (_) {
            localDeps[depId] = builtinRequire(depId) || {};
          }
        }
      }

      const modRequire = (id) => {
        if (id in localDeps) return localDeps[id];
        const b = builtinRequire(id);
        return b !== null ? b : {};
      };

      const mod = { exports: {} };
      let execCode = code;
      try {
        const fn = new Function("exports", "require", "module", "__filename", "__dirname", "fetch", "Buffer", "process", execCode);
        fn(mod.exports, modRequire, mod, url, url.replace(/\/[^/]+$/, ""), vegaFetch, BufferPoly, ProcessPoly);
      } catch (evalErr) {
        if (/Unexpected token ['"]?export/i.test(String(evalErr && evalErr.message || ""))) {
          execCode = execCode
            .replace(/export\s+async\s+function\s+(\w+)/g, "exports.$1 = async function $1")
            .replace(/export\s+function\s+(\w+)/g, "exports.$1 = function $1")
            .replace(/export\s+(?:const|let|var)\s+(\w+)\s*=/g, "exports.$1 =")
            .replace(/export\s+default\s+/g, "module.exports = ");
          const fn2 = new Function("exports", "require", "module", "__filename", "__dirname", "fetch", "Buffer", "process", execCode);
          fn2(mod.exports, modRequire, mod, url, url.replace(/\/[^/]+$/, ""), vegaFetch, BufferPoly, ProcessPoly);
        } else {
          throw evalErr;
        }
      }
      MOD_CACHE.set(relPath, mod.exports);
      return mod.exports;
    })();
    MOD_INFLIGHT.set(relPath, p);
    try {
      return await p;
    } finally {
      MOD_INFLIGHT.delete(relPath);
    }
  }

  async function loadModule(providerValue, modName) {
    const relPath = `${encodeURIComponent(providerValue)}/${modName}.js`;
    return loadModuleByPath(relPath, null);
  }

  // ---- Manifest & settings state ----
  const BUNDLED_MANIFEST = [{"type": "source", "name": "Zenda-Cross", "disabled": true}, {"display_name": "VMovies", "value": "vega", "version": "2.54", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/vega.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "MultiStream", "value": "autoEmbed", "version": "3.13", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/autoEmbed.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "CNCVerse", "value": "cncverse", "version": "1.10", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/cncverse.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "MoviesDrive", "value": "drive", "version": "2.32", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/drive.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "MultiMovies", "value": "multi", "version": "1.5", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/multi.png", "type": "global", "disabled": true}, {"display_name": "4khdHub", "value": "4khdhub", "version": "2.22", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/4khdhub.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "Cinewood", "value": "1cinevood", "version": "1.39", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/1cinevood.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "World4uFree", "value": "world4u", "version": "1.8", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/world4u.png", "type": "global", "disabled": true}, {"display_name": "KatMoviesHd", "value": "katmovies", "version": "1.41", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/katmovies.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "MoviesMod", "value": "mod", "version": "2.16", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/mod.png", "type": "global", "disabled": false}, {"display_name": "UHDMovies", "value": "uhd", "version": "2.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/uhd.webp", "type": "global", "disabled": false}, {"display_name": "ProtonMovies", "value": "protonMovies", "version": "1.7", "icon": "", "type": "global", "disabled": true}, {"display_name": "CinemaLuxe", "value": "cinemaLuxe", "version": "1.21", "icon": "", "type": "global", "disabled": true, "hasSettings": true}, {"display_name": "FilmyFly", "value": "filmyfly", "version": "1.10", "icon": "", "type": "global", "disabled": true}, {"display_name": "MovieBox App", "value": "movieBox", "version": "2.6", "icon": "", "type": "global", "disabled": true}, {"display_name": "MovieBox Web", "value": "movieBoxWeb", "version": "2.17", "hasSettings": true, "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/movieBoxWeb.png", "type": "global", "disabled": false}, {"display_name": "GokuHD", "value": "gokuHD", "version": "1.8", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/gokuHD.png", "type": "global", "disabled": false}, {"display_name": "DramaCool", "value": "dramacool", "version": "1.5", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/dramacool.png", "type": "global", "disabled": false}, {"display_name": "MKVDrama", "value": "mkvDrama", "version": "1.74", "icon": "", "type": "global", "disabled": true, "hasSettings": true}, {"display_name": "EonMovies", "value": "eonMovies", "version": "1.19", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/eonMovies.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "Movies4U", "value": "movies4u", "version": "1.34", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/movies4u.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "KmMovies", "value": "kmMovies", "version": "2.36", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/kmMovies.png", "type": "global", "disabled": true, "hasSettings": true}, {"display_name": "Zeefliz", "value": "zeefliz", "version": "1.42", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/zeefliz.jpg", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "KatMovieFix", "value": "katMovieFix", "version": "1.18", "icon": "", "type": "global", "disabled": true, "hasSettings": true}, {"display_name": "Ringz", "value": "ringz", "version": "1.2", "icon": "", "type": "global", "disabled": true}, {"display_name": "NetflixMirror", "value": "netflixMirror", "version": "2.17", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/netflixMirror.webp", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "PrimeMirror", "value": "primeMirror", "version": "2.16", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/primeMirror.webp", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "DisneyMirror", "value": "disneyMirror", "version": "2.8", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/disneyMirror.webp", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "HdHub4u", "value": "hdhub4u", "version": "2.31", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/hdhub4u.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "Ogomovies", "value": "ogomovies", "version": "1.1", "icon": "", "type": "india", "disabled": true}, {"display_name": "A.111477", "value": "a111477", "version": "1.8", "icon": "", "type": "english", "disabled": true}, {"display_name": "VadaPav", "value": "vadapav", "version": "1.1", "icon": "", "type": "global", "disabled": true}, {"display_name": "MoviesApi", "value": "moviesApi", "version": "1.1", "icon": "", "type": "english", "disabled": true}, {"display_name": "MoviezWap", "value": "moviezwap", "version": "1.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/moviezwap.png", "type": "india", "disabled": false}, {"display_name": "ShowBox", "value": "showbox", "version": "1.9", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/showbox.png", "type": "english", "hasSettings": true, "disabled": false}, {"display_name": "RidoMovies", "value": "ridoMovies", "version": "1.4", "icon": "", "type": "english", "disabled": true}, {"display_name": "FlixHQ", "value": "flixhq", "version": "1.1", "icon": "", "type": "english", "disabled": true}, {"display_name": "Primewire", "value": "primewire", "version": "1.4", "icon": "", "type": "english", "disabled": true}, {"display_name": "HiAnime", "value": "hiAnime", "version": "1.3", "icon": "", "type": "english", "disabled": true}, {"display_name": "Animetsu", "value": "animetsu", "version": "1.11", "icon": "", "type": "english", "disabled": true}, {"display_name": "TokyoInsider", "value": "tokyoInsider", "version": "1.1", "icon": "", "type": "english", "disabled": true}, {"display_name": "KissKh", "value": "kissKh", "version": "1.6", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/kissKh.png", "type": "english", "disabled": false}, {"display_name": "Dooflix", "value": "dooflix", "version": "1.5", "icon": "", "type": "india", "disabled": true}, {"display_name": "RogMovies", "value": "luxMovies", "version": "2.38", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/luxMovies.png", "type": "india", "disabled": false, "hasSettings": true}, {"display_name": "TopMovies", "value": "topmovies", "version": "1.20", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/topmovies.png", "type": "india", "disabled": false, "hasSettings": true}, {"display_name": "GuardaHD", "value": "guardahd", "version": "2.0", "icon": "", "type": "italy", "disabled": true}, {"display_name": "SkyMovieHD", "value": "skyMovieHD", "version": "1.18", "icon": "", "type": "global", "disabled": true, "hasSettings": true}, {"display_name": "Joya9tv", "value": "Joya9tv", "version": "1.20", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/Joya9tv.png", "type": "india", "disabled": true, "hasSettings": true}, {"display_name": "AnimeStream", "value": "uniquestream", "version": "1.2", "icon": "", "type": "english", "disabled": true}, {"display_name": "Torrentio", "value": "torrentio", "version": "1.22", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/torrentio.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "CineFreak", "value": "cinefreak", "version": "1.100", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/cinefreak.png", "type": "global", "hasSettings": true, "disabled": true}, {"icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/anikoto.png", "display_name": "Anikoto", "value": "anikoto", "version": "2.4", "type": "anime", "disabled": false}, {"icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/kickAssAnime.png", "display_name": "KickAssAnime", "value": "kickAssAnime", "version": "1.7", "type": "anime", "disabled": false}, {"display_name": "AnimeSub+", "value": "animesub", "version": "2.0", "linkIdentity": {"titleField": "malId", "titlePrefix": "mal:", "episodeField": "kitsuId", "episodePrefix": "kitsu:", "seriesSeparator": ":"}, "icon": "https://animesub.duckdns.org/assets/logo.png", "type": "anime", "disabled": false, "hasSettings": true}, {"display_name": "Everything", "value": "everything", "version": "1.7", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/everything.png", "type": "global", "disabled": true}, {"display_name": "Castle TV", "value": "castle", "version": "1.3", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/castle.png", "type": "global", "disabled": false}, {"display_name": "AnimeSalt", "value": "animesalt", "version": "1.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/animesalt.png", "type": "anime", "disabled": false, "hasSettings": true}, {"display_name": "AnimeWorld", "value": "animeworld", "version": "1.1", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/animeworld.png", "type": "anime", "disabled": false, "hasSettings": true}, {"display_name": "MovieLinkBD", "value": "movielinkdb", "version": "1.04", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/movielinkdb.png", "type": "india", "disabled": false}, {"display_name": "MX Player", "value": "mxplayer", "version": "1.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/mxplayer.png", "type": "india", "disabled": false}, {"display_name": "YouTube", "value": "youtube", "version": "1.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/youtube.png", "type": "global", "disabled": false, "hasSettings": true}, {"display_name": "Kartoons", "value": "kartoons", "version": "1.12", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/kartoons.png", "type": "anime", "disabled": false, "hasSettings": true}, {"display_name": "1Flex", "value": "1flex", "version": "1.1.3", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/1flex.png", "type": "global", "disabled": false}, {"display_name": "Internet Archive", "value": "internetArchive", "version": "1.2", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/internetArchive.png", "type": "global", "disabled": false, "hasSettings": true, "moduleVersionHeader": true}, {"display_name": "Rareanimes", "value": "rareanimes", "version": "1.2", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/rareanimes.png", "type": "india", "disabled": false, "moduleVersionHeader": true}, {"display_name": "DurbinLive", "value": "durbinLive", "version": "1.4", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/durbinLive-square.jpg", "type": "global", "disabled": true, "moduleVersionHeader": true}, {"display_name": "LiveTG TV", "value": "liveTgTv", "version": "1.6", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/liveTgTv.jpg", "type": "global", "disabled": true, "moduleVersionHeader": true}, {"display_name": "AniDream", "value": "aniDream", "version": "1.7", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/aniDream.png", "type": "anime", "disabled": false, "moduleVersionHeader": true}, {"display_name": "ExtraFlix", "value": "extraflix", "version": "1.1", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/extraflix.png", "type": "global", "disabled": false, "moduleVersionHeader": true}, {"display_name": "Kartoons2", "value": "kartoons2", "version": "1.02", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/kartoons.png", "type": "anime", "disabled": false}, {"display_name": "Live TV", "value": "liveTv", "version": "1.1", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/liveTv.png", "type": "global", "disabled": false, "moduleVersionHeader": true}, {"display_name": "PirateXPlay", "value": "piratexplay", "version": "1.0", "icon": "https://cdn.jsdelivr.net/gh/Zenda-Cross/vega-providers@main/assets/piratexplay.png", "type": "anime", "disabled": false, "moduleVersionHeader": true}];
  let MANIFEST = lsGet("vegaManifest1", null);
  if (!Array.isArray(MANIFEST) || !MANIFEST.length) {
    MANIFEST = BUNDLED_MANIFEST.slice();
  }
  const PRIORITY_ORDER = ["moviebox", "castle", "movieBoxWeb"];
  function providerPriority(val) {
    const idx = PRIORITY_ORDER.indexOf(val);
    return idx >= 0 ? idx : 999;
  }
  function sortProvidersByPriority(list) {
    return list.slice().sort((a, b) => providerPriority(a.value) - providerPriority(b.value));
  }

  const DEFAULT_ENABLED = (Array.isArray(BUNDLED_MANIFEST) && BUNDLED_MANIFEST.length)
    ? BUNDLED_MANIFEST.map(p => p.value)
    : DEFAULT_ENABLED_FALLBACK;

  let ENABLED = new Set(lsGet("vegaEnabled2", DEFAULT_ENABLED));

  // ---- first-open install: every working provider's modules are downloaded once and kept in IndexedDB ----
  const INSTALL_MODS = ["posts", "meta", "episodes", "stream"];
  let _installingAll = false;
  let INSTALL = { done: 0, total: 0, failed: 0, finished: false, running: false };
  function installList() {
    return sortProvidersByPriority(getManifest().filter(p => p && p.value && !p.disabled));
  }
  function installFingerprint() {
    return installList().map(p => p.value + "@" + (p.version || "")).join("|");
  }
  function emitInstall() {
    try { global.dispatchEvent(new CustomEvent("vega:install", { detail: Object.assign({}, INSTALL) })); } catch (_) {}
  }
  async function installAllProviders(force) {
    if (_installingAll) return;
    const list = installList();
    const fp = installFingerprint();
    const saved = lsGet("vegaInstall2", null);
    if (!force && saved && saved.fp === fp && saved.ok) {
      INSTALL = { done: list.length * INSTALL_MODS.length, total: list.length * INSTALL_MODS.length, failed: 0, finished: true, running: false };
      emitInstall();
      return;
    }
    _installingAll = true;
    try {
      const tasks = [];
      for (const p of list) {
        const enc = encodeURIComponent(p.value);
        for (const m of INSTALL_MODS) tasks.push(`${enc}/${m}.js`);
      }
      INSTALL = { done: 0, total: tasks.length, failed: 0, finished: false, running: true };
      emitInstall();
      let idx = 0;
      const worker = async () => {
        while (idx < tasks.length) {
          const rel = tasks[idx++];
          try {
            await fetchAndCacheModuleCode(rel);
          } catch (e) {
            // a provider that simply has no such module (HTTP 404) is not a failure
            if (!/HTTP 404/.test(String(e && e.message || e))) INSTALL.failed++;
          }
          INSTALL.done++;
          if (INSTALL.done % 4 === 0 || INSTALL.done === INSTALL.total) emitInstall();
        }
      };
      await Promise.all(Array.from({ length: 8 }, () => worker()));
      INSTALL.running = false;
      INSTALL.finished = true;
      // only mark as installed when nothing failed; otherwise the next launch retries the missing modules
      lsSet("vegaInstall2", { fp, ok: INSTALL.failed === 0, ts: Date.now() });
      emitInstall();
    } finally {
      _installingAll = false;
      INSTALL.running = false;
    }
  }
  function installState() { return Object.assign({}, INSTALL); }

  async function init() {
    if (!Array.isArray(MANIFEST) || !MANIFEST.length) {
      MANIFEST = BUNDLED_MANIFEST.slice();
    }
    loadBaseUrls(false).catch(() => {});
    // use the bundled/cached manifest right away, then refresh it from our repo and install every provider
    try { await Promise.race([refreshManifest(true), new Promise(r => setTimeout(r, 6000))]); } catch (_) {}
    // installing every provider is heavy: wait until the app has settled
    setTimeout(() => installAllProviders(false).catch(() => {}), 15000);
    return MANIFEST;
  }

  async function refreshManifest(silent) {
    try {
      const res = await axios.get(MANIFEST_URL, { timeout: 12000 });
      if (Array.isArray(res.data) && res.data.length) {
        MANIFEST = res.data;
        lsSet("vegaManifest1", MANIFEST);
        try { global.dispatchEvent(new CustomEvent("vega:manifest")); } catch (_) {}
        return MANIFEST;
      }
    } catch (e) {
      if (!silent) throw e;
    }
    return MANIFEST;
  }

  function getManifest() {
    return Array.isArray(MANIFEST) ? MANIFEST : [];
  }

  function getProvider(value) {
    return getManifest().find(p => p.value === value) || null;
  }

  function isEnabled(value) {
    return ENABLED.has(value);
  }

  function setEnabled(value, on) {
    if (on) ENABLED.add(value);
    else ENABLED.delete(value);
    lsSet("vegaEnabled2", [...ENABLED]);
  }

  function resetDefaults() {
    ENABLED = new Set(DEFAULT_ENABLED);
    lsSet("vegaEnabled2", [...ENABLED]);
  }

  function getEnabledProviders() {
    return sortProvidersByPriority(getManifest().filter(p => ENABLED.has(p.value)));
  }

  // ---- Catalogue, Search, Meta, Episodes, Stream ----
  function pickCatalogEntries(catalogMod, category) {
    const cat = Array.isArray(catalogMod.catalog) ? catalogMod.catalog : [];
    const genres = Array.isArray(catalogMod.genres) ? catalogMod.genres : [];
    const all = [...cat, ...genres];
    if (!all.length) return [];
    const want = String(category || "discover").toLowerCase();
    let picks = [];
    if (want === "movies") {
      picks = all.filter(c => /movie|film|bollywood|hollywood|4k|uhd/i.test((c.title || "") + " " + (c.filter || "")));
    } else if (want === "series") {
      picks = all.filter(c => /series|tv|show|web|drama|season|episode/i.test((c.title || "") + " " + (c.filter || "")));
    } else if (want === "anime") {
      picks = all.filter(c => /anime|cartoon|ova|sub|dub/i.test((c.title || "") + " " + (c.filter || "")));
    }
    if (!picks.length) picks = cat.length ? cat : all;
    return picks.slice(0, 2);
  }

  function makeSignal() {
    try { return new AbortController().signal; } catch (_) { return { aborted: false, addEventListener: function(){}, removeEventListener: function(){} }; }
  }

  async function catalogue(providerValue, category, page) {
    const pInfo = getProvider(providerValue);
    if (category === "anime" && pInfo && pInfo.type !== "anime" && pInfo.type !== "global") {
      return { ok: true, sections: [] };
    }
    const [catMod, postsMod] = await Promise.all([
      loadModule(providerValue, "catalog"),
      loadModule(providerValue, "posts")
    ]);
    const getPosts = postsMod.getPosts || postsMod.default?.getPosts;
    if (typeof getPosts !== "function") return { ok: false, error: "getPosts missing" };

    const entries = pickCatalogEntries(catMod, category);
    const sections = [];
    for (const entry of entries) {
      try {
        const list = await getPosts({
          filter: entry.filter || "",
          page: page || 1,
          providerValue,
          signal: makeSignal(),
          providerContext
        });
        const items = (Array.isArray(list) ? list : []).filter(x => x && x.title && x.link).map(x => ({
          id: x.link,
          name: String(x.title).trim(),
          poster: String(x.image || "").replace(/^\/\//, "https://"),
          isTv: category === "series",
          vegaProvider: providerValue,
          vegaLink: x.link
        }));
        if (items.length) {
          sections.push({
            title: entry.title || (pInfo ? pInfo.display_name : providerValue),
            type: "VEGA",
            items
          });
        }
      } catch (_) {}
    }
    return { ok: true, sections };
  }

  async function search(providerValue, query, page) {
    const postsMod = await loadModule(providerValue, "posts");
    const getSearchPosts = postsMod.getSearchPosts || postsMod.default?.getSearchPosts;
    const getPosts = postsMod.getPosts || postsMod.default?.getPosts;
    let list;
    if (typeof getSearchPosts === "function") {
      list = await getSearchPosts({
        searchQuery: String(query || ""),
        page: page || 1,
        providerValue,
        signal: makeSignal(),
        providerContext
      });
    } else if (typeof getPosts === "function") {
      list = await getPosts({
        filter: String(query || ""),
        page: page || 1,
        providerValue,
        signal: makeSignal(),
        providerContext
      });
    } else {
      return { ok: false, error: "getSearchPosts missing" };
    }
    const items = (Array.isArray(list) ? list : []).filter(x => x && x.title && x.link).map(x => ({
      id: x.link,
      name: String(x.title).trim(),
      poster: String(x.image || "").replace(/^\/\//, "https://"),
      isTv: false,
      vegaProvider: providerValue,
      vegaLink: x.link
    }));
    return { ok: true, items };
  }

  async function meta(providerValue, link) {
    const metaMod = await loadModule(providerValue, "meta");
    const getMeta = metaMod.getMeta || metaMod.default?.getMeta;
    if (typeof getMeta !== "function") return { ok: false, error: "getMeta missing" };
    const info = await getMeta({ link, provider: providerValue, signal: makeSignal(), providerContext });
    return { ok: true, meta: info || {} };
  }

  async function episodes(providerValue, url) {
    const epMod = await loadModule(providerValue, "episodes");
    const getEpisodes = epMod.getEpisodes || epMod.default?.getEpisodes;
    if (typeof getEpisodes !== "function") return { ok: false, error: "getEpisodes missing" };
    const list = await getEpisodes({ url, signal: makeSignal(), providerContext });
    return { ok: true, episodes: Array.isArray(list) ? list : [] };
  }

  function inferFormat(typeStr, url) {
    const t = String(typeStr || "").toLowerCase();
    const u = String(url || "").split("?")[0].toLowerCase();
    if (t === "m3u8" || t === "hls" || u.endsWith(".m3u8")) return "HLS";
    if (t === "mpd" || t === "dash" || u.endsWith(".mpd")) return "DASH";
    return "MP4";
  }

  // Map a pixel height to the buckets the player understands.
  function qBucket(n) {
    n = Number(n) || 0;
    if (n >= 1900) return "2160";
    if (n >= 1000) return "1080";
    if (n >= 600) return "720";
    if (n >= 400) return "480";
    if (n >= 200) return "360";
    return "";
  }
  // Pull a quality out of ONE piece of text. `loose` also accepts words like 4K / UHD / FHD / HD / SD, but only as
  // separate words, so "hdhub4u", "UHDMovies" or a domain can never force a quality.
  function qualityFrom(text, loose) {
    const s = String(text || "");
    let m = /(?:^|[^0-9a-z])(2160|1440|1080|720|576|540|480|360|240)\s*[pi]?(?![0-9])/i.exec(s);
    if (m) return qBucket(m[1]);
    m = /(?:^|[^0-9a-z])\d{3,4}\s*[x×]\s*(\d{3,4})(?![0-9])/i.exec(s);   // 1920x1080
    if (m) return qBucket(m[1]);
    if (!loose) return "";
    if (/(?:^|[^a-z0-9])(4k|uhd|ultra[\s._-]?hd)(?![a-z0-9])/i.test(s)) return "2160";
    if (/(?:^|[^a-z0-9])(fhd|full[\s._-]?hd)(?![a-z0-9])/i.test(s)) return "1080";
    if (/(?:^|[^a-z0-9])hd(?![a-z0-9])/i.test(s)) return "720";
    if (/(?:^|[^a-z0-9])sd(?![a-z0-9])/i.test(s)) return "480";
    return "";
  }
  // The provider's own quality field wins, then the variant title, then the server label; the URL is used last
  // and only for an explicit number such as "1080p".
  function inferQuality(q, server, url) {
    return qualityFrom(q, true) || qualityFrom(server, true) || qualityFrom(String(url || "").split("?")[0], false) || "";
  }

  function pickEpisodeLink(epList, se, ep) {
    if (!Array.isArray(epList) || !epList.length) return "";
    const seNum = Number(se) || 1;
    const epNum = Number(ep) || 1;
    const sePad = String(seNum).padStart(2, "0");
    const epPad = String(epNum).padStart(2, "0");
    const reExact = new RegExp(`(?:s0*${seNum}\\s*e0*${epNum}\\b|episode\\s*0*${epNum}\\b|\\bep?\\s*0*${epNum}\\b|\\b${epPad}\\b)`, "i");
    const hit = epList.find(x => reExact.test(String(x.title || "")));
    if (hit && hit.link) return hit.link;
    if (epList[epNum - 1] && epList[epNum - 1].link) return epList[epNum - 1].link;
    return epList[0].link || "";
  }

  async function streams(providerValue, v, se, ep, isDl) {
    const baseLink = v.subjectId || v.vegaLink || "";
    const mediaType = v.isTv ? "series" : "movie";
    const streamMod = await loadModule(providerValue, "stream");
    const getStream = streamMod.getStream || streamMod.default?.getStream;
    if (typeof getStream !== "function") return { ok: false, error: "getStream missing" };

    const candidates = [];
    if (v.episodesLink) {
      const epRes = await episodes(providerValue, v.episodesLink);
      if (epRes.ok && epRes.episodes.length) {
        const epLink = pickEpisodeLink(epRes.episodes, se, ep);
        if (epLink) candidates.push({ link: epLink, type: mediaType, qualityHint: v.lang || "" });
      }
    } else if (Array.isArray(v.directLinks) && v.directLinks.length) {
      let chosenDl = v.directLinks[0];
      if (v.isTv && v.directLinks.length > 1) {
        const epL = pickEpisodeLink(v.directLinks, se, ep);
        chosenDl = v.directLinks.find(d => d.link === epL) || chosenDl;
      }
      if (chosenDl && chosenDl.link) {
        candidates.push({ link: chosenDl.link, type: chosenDl.type || mediaType, qualityHint: v.lang || chosenDl.title || "" });
      }
    } else if (v.needsMetaLookup && baseLink) {
      let linkList = [];
      try {
        const mRes = await meta(providerValue, baseLink);
        if (mRes.ok && mRes.meta && Array.isArray(mRes.meta.linkList)) {
          linkList = mRes.meta.linkList;
        }
      } catch (_) {}

      if (linkList.length) {
        const ordered = linkList.slice();
        if (v.isTv && se > 0) {
          const seRe = new RegExp(`(?:season\\s*0*${se}\\b|\\bs0*${se}\\b)`, "i");
          ordered.sort((a, b) => (seRe.test(String(b.title || "")) ? 1 : 0) - (seRe.test(String(a.title || "")) ? 1 : 0));
        }
        for (const entry of ordered.slice(0, 3)) {
          const qHint = [entry.quality, entry.title].filter(Boolean).join(" ");
          if (entry.episodesLink) {
            try {
              const epRes = await episodes(providerValue, entry.episodesLink);
              if (epRes.ok && epRes.episodes.length) {
                const epLink = pickEpisodeLink(epRes.episodes, se, ep);
                if (epLink) candidates.push({ link: epLink, type: mediaType, qualityHint: qHint });
              }
            } catch (_) {}
          } else if (Array.isArray(entry.directLinks) && entry.directLinks.length) {
            let dl = entry.directLinks[0];
            if (v.isTv && entry.directLinks.length > 1) {
              const epL = pickEpisodeLink(entry.directLinks, se, ep);
              dl = entry.directLinks.find(d => d.link === epL) || dl;
            }
            if (dl && dl.link) candidates.push({ link: dl.link, type: dl.type || mediaType, qualityHint: qHint || dl.title || "" });
          }
        }
      }
    }

    if (!candidates.length && baseLink) {
      candidates.push({ link: baseLink, type: mediaType, qualityHint: v.lang || "" });
    }
    if (!candidates.length) return { ok: false, error: "No playable link found" };

    const outStreams = [];
    const outSubs = [];
    const seenUrls = new Set();
    let lastErr = null;

    for (const cand of candidates) {
      try {
        const raw = await getStream({
          link: cand.link,
          type: cand.type || mediaType,
          signal: makeSignal(),
          isDownload: !!isDl,
          providerContext
        });
        const isUsableMediaUrl = (u) => {
          const s = String(u || "").trim();
          if (!/^https?:\/\//i.test(s)) return false;
          const clean = s.split("?")[0].toLowerCase();
          if (/\.(zip|rar|7z|tar|gz|torrent|apk|exe|html?|php)$/i.test(clean)) return false;
          return true;
        };
        const list = (Array.isArray(raw) ? raw : []).filter(s => s && isUsableMediaUrl(s.link));
        for (const s of list) {
          if (seenUrls.has(s.link)) continue;
          seenUrls.add(s.link);
          const subs = Array.isArray(s.subtitles) ? s.subtitles : [];
          for (const sub of subs) {
            if (sub && sub.uri && !outSubs.some(x => x.url === sub.uri)) {
              outSubs.push({
                url: sub.uri,
                lan: sub.language || "und",
                lanName: sub.title || sub.language || "Subtitle"
              });
            }
          }
          outStreams.push({
            url: s.link,
            format: inferFormat(s.type, s.link),
            resolutions: qualityFrom(s.quality, true) || qualityFrom(cand.qualityHint, true) || inferQuality("", s.server, s.link),
            name: s.server || (getProvider(providerValue)?.display_name || providerValue),
            headers: (s.headers && typeof s.headers === "object") ? s.headers : {},
            langs: v.lang || "",
            size: s.size || "",
            subtitles: subs.map(sub => ({
              url: sub.uri,
              lan: sub.language || "und",
              lanName: sub.title || sub.language || "Subtitle"
            })).filter(x => x.url)
          });
        }
      } catch (e) { lastErr = e; }
      // For playback, stop as soon as we have streams unless downloading where all qualities help
      if (!isDl && outStreams.length > 0) break;
    }

    if (!outStreams.length) return { ok: false, error: lastErr ? String(lastErr.message || lastErr) : "Provider returned no playable streams for this title" };
    return { ok: true, streams: outStreams, subs: outSubs };
  }

  async function httpGetJson(url) {
    const res = await axios.get(url, { timeout: 12000 });
    if (typeof res.data === "string") return JSON.parse(res.data);
    return res.data;
  }

  global.VegaHub = {
    httpGetJson,
    MANIFEST_URL,
    init,
    refreshManifest,
    installAllProviders,
    installState,
    getManifest,
    getProvider,
    isEnabled,
    setEnabled,
    resetDefaults,
    getEnabledProviders,
    getBaseUrl,
    catalogue,
    search,
    meta,
    episodes,
    streams
  };
})(window);
