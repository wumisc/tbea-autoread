package io.github.wumisc.tbeaautoread;

/**
 * 注入到 TBe+ 新闻 H5 页面里的自动化脚本。
 * 注意：这里刻意不使用反斜杠转义，方便直接用 Java 文本块保存。
 */
final class AutoJs {
    static final String SCRIPT = """
(function () {
  if (window.__tbeaAutoRead && window.__tbeaAutoRead.version >= 7) {
    return "installed";
  }
  var VERSION = 7;
  var STORE_KEY = "tbea_autoread_state_v7";
  var S = {
    version: VERSION,
    runToken: "",
    phase: "idle",
    status: "空闲",
    read: 0,
    liked: 0,
    failed: 0,
    current: "",
    running: false,
    stopFlag: false,
    logSeq: 0,
    logs: [],
    processed: [],
    emptyScrolls: 0,
    config: { maxArticles: 0, maxScrolls: 60, scrollDelay: 700 }
  };
  var DROP_CHARS = " \\t\\r\\n，。！？、,.!?：:；“”\\"'（）()《》<>【】[]|·—-";

  function sleep(ms) {
    return new Promise(function (r) { setTimeout(r, ms); });
  }

  function log(msg) {
    S.logSeq++;
    var line = String(msg == null ? "" : msg);
    S.logs.push({ id: S.logSeq, msg: line });
    if (S.logs.length > 30) S.logs.shift();
    try { console.log("[TBeAuto] " + line); } catch (e) {}
  }

  try {
    window.addEventListener("unhandledrejection", function (ev) {
      var r = ev && ev.reason;
      var m = r && (r.message || r.msg || (r.data && r.data.msg)) || String(r || "未知错误");
      log("页面异步异常：" + shorten(m, 90));
    });
  } catch (e) {}

  function compact(s) {
    var raw = String(s == null ? "" : s);
    var out = "";
    for (var i = 0; i < raw.length; i++) {
      var c = raw.charAt(i);
      if (c !== " " && c !== "\\t" && c !== "\\r" && c !== "\\n" && c !== "\\u00a0" && c !== "\\u3000") out += c;
    }
    return out;
  }

  function normTitle(t) {
    var s = String(t == null ? "" : t).toLowerCase();
    var out = "";
    for (var i = 0; i < s.length; i++) {
      var c = s.charAt(i);
      if (DROP_CHARS.indexOf(c) < 0) out += c;
    }
    return out;
  }

  function shorten(s, n) {
    var t = String(s == null ? "" : s);
    return t.length <= n ? t : t.slice(0, n) + "…";
  }

  function snapshot() {
    return {
      version: VERSION,
      runToken: S.runToken,
      phase: S.phase,
      status: S.status,
      read: S.read,
      liked: S.liked,
      failed: S.failed,
      current: S.current,
      logSeq: S.logSeq,
      logs: S.logs.slice(-12)
    };
  }

  function saveState() {
    try {
      sessionStorage.setItem(STORE_KEY, JSON.stringify({
        runToken: S.runToken,
        processed: S.processed,
        read: S.read,
        liked: S.liked,
        failed: S.failed,
        emptyScrolls: S.emptyScrolls
      }));
    } catch (e) {}
  }

  function restoreState(token) {
    try {
      var raw = sessionStorage.getItem(STORE_KEY);
      if (!raw) return false;
      var o = JSON.parse(raw);
      if (!o || o.runToken !== token) return false;
      S.runToken = token;
      S.processed = Array.isArray(o.processed) ? o.processed : [];
      S.read = Number(o.read || 0);
      S.liked = Number(o.liked || 0);
      S.failed = Number(o.failed || 0);
      S.emptyScrolls = Number(o.emptyScrolls || 0);
      return true;
    } catch (e) {
      return false;
    }
  }

  function pageText(el) {
    return el ? String(el.textContent || "").trim() : "";
  }

  function findUnreadLink() {
    var a = document.querySelector("a.portal-user__link");
    if (a && compact(a.textContent).indexOf("我的未读") >= 0) return a;
    var all = document.querySelectorAll("a");
    for (var i = 0; i < all.length; i++) {
      if (compact(all[i].textContent) === "我的未读" && !all[i].closest(".portal-list__item")) return all[i];
    }
    return null;
  }

  function isListPage() {
    var h = document.querySelector(".portal-list__heading h1");
    var heading = h ? compact(h.textContent) : "";
    if (heading === "我的未读") return true;
    return !!document.querySelector(".portal-list-page")
      && String(location.search || "").indexOf("unread=1") >= 0;
  }

  function isArticleView() {
    return !!(document.querySelector(".news-article") || document.querySelector(".news-loading") || document.querySelector(".news-page .news-state"));
  }

  function listItems() {
    var out = [];
    var els = document.querySelectorAll(".portal-list__item");
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      var h = el.querySelector("h2");
      var title = h ? String(h.textContent || "").trim() : "";
      if (title) out.push({ el: el, title: title, key: normTitle(title) });
    }
    return out;
  }

  function findNextItem() {
    var items = listItems();
    for (var i = 0; i < items.length; i++) {
      if (S.processed.indexOf(items[i].key) < 0) return items[i];
    }
    return null;
  }

  function hasUnprocessedItem() {
    return !!findNextItem();
  }

  function listEnded() {
    var trig = document.querySelector(".portal-list__trigger");
    return !!(trig && String(trig.textContent || "").indexOf("已经到底部") >= 0);
  }

  function listEmpty() {
    return !!document.querySelector(".portal-list__empty");
  }

  function listLoading() {
    var trig = document.querySelector(".portal-list__trigger");
    return !!(trig && String(trig.textContent || "").indexOf("载入中") >= 0);
  }

  function isWindowScroller(el) {
    return !el || el === window || el === document.scrollingElement
      || el === document.documentElement || el === document.body;
  }

  function getScroller() {
    var candidates = [];
    function add(el) { if (el && candidates.indexOf(el) < 0) candidates.push(el); }
    var sels = [".news-page", ".news-page__main", ".news-article",
      ".portal-list-page", ".portal-list", ".portal-list__content"];
    for (var s = 0; s < sels.length; s++) {
      var found = document.querySelectorAll(sels[s]);
      for (var k = 0; k < found.length; k++) add(found[k]);
    }
    var start = document.querySelector(".news-article") || document.querySelector(".portal-list__content");
    var hops = 0;
    while (start && hops < 12) {
      add(start);
      start = start.parentElement;
      hops++;
    }
    add(document.scrollingElement || document.documentElement);
    add(document.body);
    var best = null;
    var bestScore = 0;
    for (var i = 0; i < candidates.length; i++) {
      var el = candidates[i];
      var diff = 0;
      try { diff = el.scrollHeight - el.clientHeight; } catch (e) { diff = 0; }
      if (diff <= 12) continue;
      var scrollable = false;
      if (isWindowScroller(el)) {
        scrollable = true;
      } else {
        try {
          var st = window.getComputedStyle(el);
          var oy = st ? String(st.overflowY || "") : "";
          scrollable = (oy === "auto" || oy === "scroll" || oy === "overlay");
        } catch (e) {}
      }
      if (scrollable && diff > bestScore) {
        best = el;
        bestScore = diff;
      }
    }
    return best || document.scrollingElement || document.documentElement;
  }

  function scrollHeight() {
    var el = getScroller();
    if (isWindowScroller(el)) {
      var a = document.documentElement ? document.documentElement.scrollHeight : 0;
      var b = document.body ? document.body.scrollHeight : 0;
      return Math.max(a, b);
    }
    return el.scrollHeight;
  }

  function scrollY() {
    var el = getScroller();
    if (isWindowScroller(el)) {
      return window.pageYOffset || (document.documentElement ? document.documentElement.scrollTop : 0) || (document.body ? document.body.scrollTop : 0) || 0;
    }
    return el.scrollTop || 0;
  }

  function viewportH() {
    var el = getScroller();
    if (isWindowScroller(el)) {
      return window.innerHeight || (document.documentElement ? document.documentElement.clientHeight : 0) || 800;
    }
    return el.clientHeight || window.innerHeight || 800;
  }

  function scrollByY(step) {
    var el = getScroller();
    if (isWindowScroller(el)) {
      try { window.scrollBy(0, step); } catch (e) {}
    } else {
      el.scrollTop = (el.scrollTop || 0) + step;
    }
  }

  function scrollWindowBottom() {
    var el = getScroller();
    if (isWindowScroller(el)) {
      var h = scrollHeight();
      try { window.scrollTo(0, h); } catch (e) {}
      try { if (document.documentElement) document.documentElement.scrollTop = h; } catch (e) {}
      try { if (document.body) document.body.scrollTop = h; } catch (e) {}
    } else {
      el.scrollTop = el.scrollHeight;
    }
  }

  function likeButton() {
    return document.querySelector('.news-article__footer button[aria-label="点赞"], .news-article__footer button[aria-label="取消点赞"], button.praise-num, button.praise-active');
  }

  function isAlreadyLiked(btn) {
    if (!btn) return false;
    return btn.getAttribute("aria-label") === "取消点赞"
      || String(btn.className || "").indexOf("praise-active") >= 0
      || btn.getAttribute("aria-pressed") === "true";
  }

  function active(token) {
    return S.running && !S.stopFlag && S.runToken === token;
  }

  async function waitUntil(fn, timeoutMs, token) {
    var deadline = Date.now() + timeoutMs;
    while (active(token) && Date.now() < deadline) {
      try { if (fn()) return true; } catch (e) {}
      await sleep(300);
    }
    return false;
  }

  function finishDone(reason) {
    if (!S.running) return;
    S.running = false;
    S.stopFlag = false;
    S.phase = "done";
    if (reason) log(reason);
    var summary = "已完成：共读 " + S.read + " 篇，点赞 " + S.liked + " 篇"
      + (S.failed > 0 ? "（" + S.failed + " 篇未确认）" : "");
    S.status = summary;
    log(summary);
    saveState();
  }

  async function readAndLike(token) {
    var ok = await waitUntil(function () { return !!document.querySelector(".news-article"); }, 15000, token);
    if (!ok) {
      var state = document.querySelector(".news-state");
      var st = pageText(state);
      if (st.indexOf("登录后查看文章") >= 0) {
        S.phase = "error";
        S.status = "TBe+ 登录状态失效，请重新登录后再试";
        log(S.status);
        S.running = false;
        S.stopFlag = true;
        return { opened: false, liked: false, error: "login" };
      }
      if (st.indexOf("文章加载失败") >= 0 || st.indexOf("文章地址无效") >= 0) {
        log("文章未能加载：" + shorten(st, 30));
        return { opened: false, liked: false, error: "load" };
      }
      log("等待文章正文超时");
      return { opened: false, liked: false, error: "timeout" };
    }

    var art = document.querySelector(".news-article");
    var titleEl = art ? art.querySelector(".news-article__header h1, h1") : null;
    var title = titleEl ? String(titleEl.textContent || "").trim() : (S.current || document.title || "");
    S.current = shorten(title, 26);
    S.status = "阅读中：" + S.current;
    log("开始阅读：" + shorten(title, 34));

    var steps = 0;
    var stable = 0;
    var maxScrolls = Math.max(10, Number(S.config.maxScrolls || 60));
    var delay = Math.max(260, Math.min(1200, Math.round(Number(S.config.scrollDelay || 700) * 0.72)));
    while (active(token) && steps < maxScrolls) {
      var h = scrollHeight();
      var atBottom = scrollY() + viewportH() >= h - 12;
      if (atBottom) {
        await sleep(520);
        var h2 = scrollHeight();
        if (h2 <= h + 4) {
          stable++;
          if (stable >= 2) break;
        } else {
          stable = 0;
        }
      }
      var step = Math.max(260, Math.round(viewportH() * 0.72));
      scrollByY(step);
      steps++;
      await sleep(delay);
    }
    log("已滑到文章底部（共 " + steps + " 次上滑）");
    await sleep(500);

    var btn = likeButton();
    for (var w = 0; w < 16 && !btn && active(token); w++) {
      await sleep(300);
      btn = likeButton();
    }
    if (!btn) {
      log("未找到点赞按钮");
      return { opened: true, liked: false };
    }
    if (isAlreadyLiked(btn)) {
      log("该文章已经点过赞，跳过点赞");
      return { opened: true, liked: true };
    }
    try { btn.scrollIntoView({ block: "center" }); } catch (e) {}
    await sleep(500);
    // 等待按钮从 disabled（例如文章还在上报阅读/初始化）恢复可点
    for (var d = 0; d < 20 && active(token); d++) {
      var b0 = likeButton();
      if (b0 && !b0.disabled) break;
      await sleep(300);
    }
    var confirmed = false;
    var lastLog = "";
    for (var attempt = 1; attempt <= 3 && active(token); attempt++) {
      btn = likeButton();
      if (!btn) { log("点赞按钮消失"); break; }
      if (isAlreadyLiked(btn)) { confirmed = true; break; }
      if (btn.disabled) {
        for (var wd = 0; wd < 16 && active(token); wd++) {
          await sleep(300);
          btn = likeButton();
          if (btn && !btn.disabled) break;
        }
      }
      if (!btn || btn.disabled) { log("点赞按钮一直被禁用（第 " + attempt + " 次）"); continue; }
      var before = String(btn.textContent || "").trim();
      var pressed0 = String(btn.getAttribute("aria-pressed") || "");
      var cls0 = String(btn.className || "");
      log("第 " + attempt + " 次点击点赞（" + before + "，pressed=" + pressed0 + "，" + cls0 + "）");
      try {
        btn.click();
      } catch (e) {
        log("触发点赞失败：" + (e && e.message ? e.message : e));
      }
      // 等接口返回并让 Vue 更新 aria-label / class；最多等 6 秒
      for (var i = 0; i < 24 && active(token); i++) {
        await sleep(250);
        var b = likeButton();
        if (isAlreadyLiked(b)) {
          confirmed = true;
          break;
        }
      }
      if (confirmed) break;
      var bAfter = likeButton();
      lastLog = bAfter
        ? ("按钮仍为：" + String(bAfter.textContent || "").trim()
          + "，aria-label=" + String(bAfter.getAttribute("aria-label") || "")
          + "，pressed=" + String(bAfter.getAttribute("aria-pressed") || "")
          + "，disabled=" + String(!!bAfter.disabled))
        : "按钮消失";
      log("第 " + attempt + " 次未确认到「取消点赞」，" + lastLog);
      await sleep(700);
    }
    if (confirmed) {
      var after = likeButton();
      log("点赞成功" + (after ? "（" + String(after.textContent || "").trim() + "）" : ""));
    } else {
      log("点赞未确认：" + (lastLog || "三次点击后仍未变为取消点赞"));
    }
    await sleep(550);
    return { opened: true, liked: confirmed };
  }

  async function loop(token) {
    while (active(token)) {
      try {
        var link = findUnreadLink();
        if (link && !isListPage() && !isArticleView()) {
          S.unknownSince = 0;
          S.phase = "running";
          S.status = "进入「我的未读」…";
          S.linkTries = Number(S.linkTries || 0) + 1;
          if (S.linkTries <= 1) {
            log("点击「我的未读」");
            try { link.click(); } catch (e) {}
            var opened = await waitUntil(isListPage, 2800, token);
            if (opened) { S.linkTries = 0; continue; }
          }
          S.linkTries = 0;
          S.lastDirectNavAt = Date.now();
          log("点击「我的未读」后未进入列表，直接跳转到未读列表");
          S.status = "正在打开「我的未读」列表…";
          try { location.href = location.origin + "/pc/list?unread=1"; } catch (e) {}
          await sleep(1500);
          continue;
        }

        if (isListPage()) {
          S.unknownSince = 0;
          S.linkTries = 0;
          if (!document.querySelector(".portal-list__item") && !listEmpty() && !listEnded()
              && !document.querySelector(".portal-list__trigger")) {
            S.phase = "running";
            S.status = "等待未读列表加载…";
            await sleep(700);
            continue;
          }
          var next = findNextItem();
          if (next) {
            S.phase = "running";
            S.current = shorten(next.title, 26);
            S.status = "打开文章：" + S.current;
            log("打开文章：" + next.title);
            var itemHref = "";
            try {
              var clickEl = next.el.tagName === "A" ? next.el : (next.el.querySelector("a") || next.el);
              itemHref = clickEl.href || clickEl.getAttribute("href") || next.el.href || next.el.getAttribute("href") || "";
              clickEl.click();
            } catch (e) { log("点击文章失败：" + e); }
            await sleep(900);
            var appeared = await waitUntil(isArticleView, 12000, token);
            if (!appeared) {
              if (itemHref) {
                log("文章页未打开，改用文章链接直接打开");
                try { location.href = itemHref; } catch (e) {}
                await sleep(1500);
                continue;
              }
              log("文章页未打开，返回列表重试");
              try { history.back(); } catch (e) {}
              await sleep(1400);
              continue;
            }
            S.processed.push(next.key);
            S.emptyScrolls = 0;
            saveState();
            continue;
          }

          if (listEmpty() || listEnded()) {
            finishDone();
            return;
          }
          if (listLoading()) {
            S.status = "加载更多未读…";
            await sleep(900);
            continue;
          }

          S.status = "滚动列表加载更多…";
          scrollWindowBottom();
          await sleep(1600);
          if (!hasUnprocessedItem() && !listEmpty() && !listEnded() && !listLoading()) {
            S.emptyScrolls++;
            if (S.emptyScrolls >= 3) {
              finishDone();
              return;
            }
            await sleep(700);
          } else {
            S.emptyScrolls = 0;
            saveState();
          }
          continue;
        }

        if (isArticleView()) {
          S.unknownSince = 0;
          var result = await readAndLike(token);
          if (!active(token)) break;
          if (result.error === "login") break;
          if (!result.opened) {
            try { history.back(); } catch (e) {}
            await sleep(1300);
            continue;
          }
          S.read++;
          if (result.liked) S.liked++;
          else S.failed++;
          saveState();
          S.status = "已读 " + S.read + " 篇" + (result.liked ? " · 已点赞" : " · 点赞未确认");
          log("第 " + S.read + " 篇完成：" + (result.liked ? "已读到底并点赞" : "已读到底，点赞未确认"));
          var maxA = Number(S.config.maxArticles || 0);
          if (maxA > 0 && S.read >= maxA) {
            finishDone("达到设定上限：" + maxA + " 篇");
            return;
          }
          S.status = "返回未读列表…";
          try { history.back(); } catch (e) {}
          var backOk = await waitUntil(isListPage, 2800, token);
          if (!backOk && active(token)) {
            log("history.back() 后仍未回到未读列表，直接跳转到未读列表");
            S.lastDirectNavAt = Date.now();
            try { location.href = location.origin + "/pc/list?unread=1"; } catch (e) {}
            await sleep(1200);
          }
          await sleep(500);
          continue;
        }

        S.phase = "running";
        if (!S.unknownSince) S.unknownSince = Date.now();
        if (Date.now() - S.unknownSince > 1800 && Date.now() - Number(S.lastDirectNavAt || 0) > 4500) {
          S.unknownSince = 0;
          S.lastDirectNavAt = Date.now();
          S.status = "正在打开「我的未读」列表…";
          log("当前页面不是未读列表，直接跳转到未读列表");
          try { location.href = location.origin + "/pc/list?unread=1"; } catch (e) {}
          await sleep(1500);
          continue;
        }
        S.status = "等待进入 TBe+「新闻」页面…";
        await sleep(700);
      } catch (e) {
        log("脚本异常：" + (e && e.message ? e.message : e));
        await sleep(900);
      }
    }
  }

  function start(token, cfg) {
    token = String(token || Date.now());
    if (cfg) {
      S.config = {
        maxArticles: Number(cfg.maxArticles || 0),
        maxScrolls: Number(cfg.maxScrolls || 60),
        scrollDelay: Number(cfg.scrollDelay || 700)
      };
    }
    if (S.running && S.runToken === token) return;
    if (S.runToken !== token) {
      var restored = restoreState(token);
      if (!restored) {
        S.runToken = token;
        S.processed = [];
        S.read = 0;
        S.liked = 0;
        S.failed = 0;
        S.emptyScrolls = 0;
        S.logs = [];
        S.logSeq = 0;
        try { sessionStorage.removeItem(STORE_KEY); } catch (e) {}
        log("开始自动阅读");
      } else {
        log("页面已刷新，继续自动阅读（已读 " + S.read + " 篇）");
      }
    }
    S.running = true;
    S.stopFlag = false;
    S.phase = "running";
    S.status = "正在启动…";
    saveState();
    loop(token);
  }

  function stop() {
    if (!S.running) return;
    S.running = false;
    S.stopFlag = true;
    S.phase = "stopped";
    var summary = "已停止：已读 " + S.read + " 篇，点赞 " + S.liked + " 篇";
    S.status = summary;
    log(summary);
    saveState();
  }

  window.__tbeaAutoRead = {
    version: VERSION,
    installed: true,
    start: start,
    stop: stop,
    getStateJson: function () { return JSON.stringify(snapshot()); }
  };
  return "installed";
})();
""";

    private AutoJs() {}
}