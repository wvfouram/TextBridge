(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const host = window.chrome && window.chrome.webview ? window.chrome.webview : null;
  const toHost = (o) => { if (host) host.postMessage(JSON.stringify(o)); };

  // ---- token: from URL fragment (set by the PC app) or local storage ----
  let token = null;
  const m = location.hash.match(/t=([0-9a-f]+)/);
  if (m) { token = m[1]; try { localStorage.setItem("tb_token", token); } catch (e) {} history.replaceState(null, "", location.pathname); }
  if (!token) { try { token = localStorage.getItem("tb_token"); } catch (e) {} }

  let convs = [];
  let current = null;        // conversation id or "new"
  let currentInfo = null;
  let attach = null;         // data URL
  let via = "sms";
  let newTo = [];
  let unread = new Set();
  try { unread = new Set(JSON.parse(localStorage.getItem("tb_unread") || "[]")); } catch (e) {}
  const saveUnread = () => { try { localStorage.setItem("tb_unread", JSON.stringify([...unread])); } catch (e) {} };

  async function api(path, opts) {
    opts = opts || {};
    opts.headers = Object.assign({ "X-Token": token || "" }, opts.headers || {});
    const r = await fetch(path, opts);
    let j = null;
    try { j = await r.json(); } catch (e) {}
    if (r.status === 401) { showPair(); throw new Error("Not paired"); }
    if (!r.ok || (j && j.ok === false)) throw new Error((j && j.error) || ("Error " + r.status));
    return j;
  }

  // ---- helpers ----
  const esc = (s) => String(s == null ? "" : s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const linkify = (s) => esc(s).replace(/(https?:\/\/[^\s<]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
  const colors = ["#c239b3", "#0078d4", "#498205", "#ca5010", "#8764b8", "#038387", "#c30052", "#4f6bed", "#986f0b", "#00b294"];
  const colorFor = (s) => { let h = 0; for (const c of String(s)) h = (h * 31 + c.charCodeAt(0)) | 0; return colors[Math.abs(h) % colors.length]; };
  const initials = (t) => { const w = String(t || "?").replace(/[^\p{L}\p{N} ]/gu, "").trim().split(/\s+/); if (!w[0]) return "#"; return (w[0][0] + (w.length > 1 && w[1] ? w[1][0] : "")).toUpperCase(); };
  function avatar(el, title) { el.style.background = colorFor(title); el.textContent = /^[+\d\s()-]+$/.test(title) ? "#" : initials(title); }
  function fmtTime(ms) {
    const d = new Date(ms), now = new Date();
    if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
    const diff = (now - d) / 86400000;
    if (diff < 6) return d.toLocaleDateString([], { weekday: "short" });
    if (d.getFullYear() === now.getFullYear()) return d.toLocaleDateString([], { month: "short", day: "numeric" });
    return d.toLocaleDateString();
  }
  function fmtDay(ms) {
    const d = new Date(ms), now = new Date();
    if (d.toDateString() === now.toDateString()) return "Today";
    const y = new Date(now); y.setDate(now.getDate() - 1);
    if (d.toDateString() === y.toDateString()) return "Yesterday";
    return d.toLocaleDateString([], { weekday: "long", month: "long", day: "numeric", year: d.getFullYear() === now.getFullYear() ? undefined : "numeric" });
  }
  let toastTimer = null;
  function toast(msg, bad) {
    const t = $("toast"); t.textContent = msg; t.className = "toast" + (bad ? " bad" : "");
    clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add("hidden"), bad ? 7000 : 3000);
  }
  function banner(msg) { const b = $("banner"); if (msg) { b.textContent = msg; b.classList.remove("hidden"); } else b.classList.add("hidden"); }

  // ---- pairing ----
  function showPair() { $("app").classList.add("hidden"); $("pair").classList.remove("hidden"); $("pairCode").focus(); }
  async function doPair() {
    const code = $("pairCode").value.replace(/\D/g, "");
    $("pairErr").textContent = "";
    try {
      const r = await fetch("/api/pair", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ code }) });
      const j = await r.json();
      if (!j.ok) throw new Error(j.error || "Pairing failed");
      token = j.token;
      try { localStorage.setItem("tb_token", token); } catch (e) {}
      toHost({ type: "token", token });
      start();
    } catch (e) { $("pairErr").textContent = e.message; }
  }
  $("pairBtn").onclick = doPair;
  $("pairCode").onkeydown = (e) => { if (e.key === "Enter") doPair(); };

  // ---- conversation list ----
  async function loadConvs() {
    convs = await api("/api/conversations");
    renderConvs();
  }
  function renderConvs() {
    const q = $("search").value.trim().toLowerCase();
    const box = $("convs");
    box.innerHTML = "";
    for (const c of convs) {
      if (q && !(c.title.toLowerCase().includes(q) || (c.addresses || []).join(" ").includes(q) || (c.snippet || "").toLowerCase().includes(q))) continue;
      const el = document.createElement("div");
      el.className = "conv" + (c.id === current ? " sel" : "") + (unread.has(c.id) ? " unread" : "");
      el.innerHTML = '<div class="avatar"></div><div class="body"><div class="row"><span class="name">' + esc(c.title) +
        (c.rcs ? '<span class="badge">RCS</span>' : "") + '</span><span class="time">' + esc(fmtTime(c.date)) +
        '</span></div><div class="snip">' + esc(c.snippet || "") + "</div></div>";
      avatar(el.querySelector(".avatar"), c.title);
      el.onclick = () => openConv(c.id);
      box.appendChild(el);
    }
  }
  $("search").oninput = renderConvs;

  // ---- one conversation ----
  async function openConv(id) {
    current = id;
    unread.delete(id); saveUnread();
    $("empty").classList.add("hidden"); $("chat").classList.remove("hidden"); $("newTo").classList.add("hidden");
    renderConvs();
    await loadMsgs(true);
    $("text").focus();
  }

  async function loadMsgs(scroll) {
    if (!current || current === "new") return;
    const id = current;
    const data = await api("/api/messages?conv=" + encodeURIComponent(id));
    if (id !== current) return;
    currentInfo = data.conv;
    $("chatTitle").textContent = currentInfo.title;
    $("chatSub").textContent = (currentInfo.addresses || []).join(", ") + (currentInfo.hasRcs ? (currentInfo.addresses.length ? "  -  " : "") + "RCS chat" : "");
    avatar($("chatAvatar"), currentInfo.title);
    // via toggle
    const both = currentInfo.canRcs && currentInfo.canSms;
    $("viaWrap").classList.toggle("hidden", !both);
    const last = data.messages[data.messages.length - 1];
    if (!both) via = currentInfo.canRcs || (currentInfo.hasRcs && !currentInfo.canSms) ? "rcs" : "sms";
    else if (scroll) via = last && last.kind === "rcs" ? "rcs" : "sms";
    paintVia();

    const box = $("msgs");
    const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
    box.innerHTML = "";
    let lastDay = "";
    for (const msg of data.messages) {
      const day = new Date(msg.date).toDateString();
      if (day !== lastDay) { lastDay = day; const d = document.createElement("div"); d.className = "day"; d.textContent = fmtDay(msg.date); box.appendChild(d); }
      const el = document.createElement("div");
      el.className = "m " + (msg.out ? "out" : "in") + " " + msg.kind + (msg.failed ? " failed" : "");
      let h = "";
      if (msg.sender) h += '<div class="sender">' + esc(msg.sender) + "</div>";
      for (const p of msg.parts || []) {
        if (p.type.startsWith("image/")) h += '<img class="pic" loading="lazy" src="/api/part?id=' + p.id + "&t=" + token + '">';
        else h += '<div class="bubble">(' + esc(p.type.split("/")[0]) + ' attachment - open on phone)</div>';
      }
      if (msg.text) h += '<div class="bubble">' + linkify(msg.text) + "</div>";
      h += '<div class="meta">' + esc(new Date(msg.date).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })) +
        " - " + msg.kind.toUpperCase() + (msg.failed ? " - NOT SENT" : "") + "</div>";
      el.innerHTML = h;
      box.appendChild(el);
    }
    box.querySelectorAll("img.pic").forEach((img) => {
      img.onclick = () => { $("lightImg").src = img.src; $("lightbox").classList.remove("hidden"); };
      img.onload = () => { if (scroll || atBottom) box.scrollTop = box.scrollHeight; };
    });
    if (scroll || atBottom) box.scrollTop = box.scrollHeight;
  }
  $("lightbox").onclick = () => $("lightbox").classList.add("hidden");

  function paintVia() {
    document.querySelectorAll(".seg").forEach((b) => b.classList.toggle("on", b.dataset.via === via));
    $("text").placeholder = via === "rcs" ? "RCS message" : (attach ? "Picture message" : "Text message");
  }
  document.querySelectorAll(".seg").forEach((b) => (b.onclick = () => { via = b.dataset.via; paintVia(); }));

  // ---- new message ----
  function startNew() {
    current = "new"; currentInfo = null; newTo = [];
    renderConvs();
    $("empty").classList.add("hidden"); $("chat").classList.remove("hidden");
    $("newTo").classList.remove("hidden");
    $("chatTitle").textContent = "New message"; $("chatSub").textContent = "";
    avatar($("chatAvatar"), "+");
    $("msgs").innerHTML = ""; $("viaWrap").classList.add("hidden"); via = "sms"; paintVia();
    renderChips(); $("toInput").value = ""; $("toInput").focus();
  }
  $("newBtn").onclick = startNew;
  function renderChips() {
    const box = $("chips"); box.innerHTML = "";
    newTo.forEach((t, i) => {
      const c = document.createElement("span"); c.className = "chip";
      c.innerHTML = esc(t.name ? t.name + " (" + t.number + ")" : t.number) + "<button>x</button>";
      c.querySelector("button").onclick = () => { newTo.splice(i, 1); renderChips(); };
      box.appendChild(c);
    });
  }
  let sugg = [], suggIdx = 0, suggTimer = null;
  $("toInput").oninput = () => {
    clearTimeout(suggTimer);
    const q = $("toInput").value.trim();
    if (!q) { $("suggest").classList.add("hidden"); return; }
    suggTimer = setTimeout(async () => {
      try { sugg = await api("/api/contacts?q=" + encodeURIComponent(q)); } catch (e) { sugg = []; }
      suggIdx = 0; paintSugg();
    }, 150);
  };
  function paintSugg() {
    const box = $("suggest"); box.innerHTML = "";
    if (!sugg.length) { box.classList.add("hidden"); return; }
    sugg.forEach((s, i) => {
      const d = document.createElement("div"); if (i === suggIdx) d.className = "act";
      d.innerHTML = esc(s.name) + "<small>" + esc(s.number) + "</small>";
      d.onmousedown = (e) => { e.preventDefault(); pick(s); };
      box.appendChild(d);
    });
    box.classList.remove("hidden");
  }
  function pick(s) { newTo.push(s); $("toInput").value = ""; sugg = []; paintSugg(); renderChips(); $("toInput").focus(); }
  $("toInput").onkeydown = (e) => {
    if (e.key === "ArrowDown" && sugg.length) { suggIdx = (suggIdx + 1) % sugg.length; paintSugg(); e.preventDefault(); }
    else if (e.key === "ArrowUp" && sugg.length) { suggIdx = (suggIdx - 1 + sugg.length) % sugg.length; paintSugg(); e.preventDefault(); }
    else if (e.key === "Enter" || e.key === "," || e.key === "Tab") {
      const v = $("toInput").value.trim();
      if (sugg.length && v) { pick(sugg[suggIdx]); e.preventDefault(); }
      else if (/^[+\d\s()-]{3,}$/.test(v)) { pick({ name: "", number: v }); e.preventDefault(); }
      else if (e.key === "Enter" && !v && newTo.length) { $("text").focus(); e.preventDefault(); }
    } else if (e.key === "Backspace" && !$("toInput").value && newTo.length) { newTo.pop(); renderChips(); }
  };
  $("toInput").onblur = () => setTimeout(() => $("suggest").classList.add("hidden"), 150);

  // ---- attachments ----
  function setAttach(file) {
    if (!file || !file.type.startsWith("image/")) { toast("Only pictures can be attached.", true); return; }
    const r = new FileReader();
    r.onload = () => { attach = r.result; $("attachImg").src = attach; $("attachPreview").classList.remove("hidden"); if (via === "rcs" && currentInfo && currentInfo.canSms) via = "sms"; paintVia(); };
    r.readAsDataURL(file);
  }
  function clearAttach() { attach = null; $("attachPreview").classList.add("hidden"); $("fileInput").value = ""; paintVia(); }
  $("attachBtn").onclick = () => $("fileInput").click();
  $("fileInput").onchange = () => { if ($("fileInput").files[0]) setAttach($("fileInput").files[0]); };
  $("attachRemove").onclick = clearAttach;
  document.addEventListener("paste", (e) => {
    if (!current) return;
    for (const it of e.clipboardData.items) if (it.type.startsWith("image/")) { setAttach(it.getAsFile()); e.preventDefault(); return; }
  });
  document.addEventListener("dragover", (e) => { if (current) { e.preventDefault(); document.body.classList.add("drop"); } });
  document.addEventListener("dragleave", (e) => { if (!e.relatedTarget) document.body.classList.remove("drop"); });
  document.addEventListener("drop", (e) => {
    document.body.classList.remove("drop");
    if (!current) return; e.preventDefault();
    const f = e.dataTransfer.files[0]; if (f) setAttach(f);
  });

  // ---- sending ----
  const ta = $("text");
  ta.oninput = () => { ta.style.height = "auto"; ta.style.height = Math.min(ta.scrollHeight, 160) + "px"; };
  ta.onkeydown = (e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); send(); } };
  $("sendBtn").onclick = send;
  let sending = false;
  async function send() {
    if (sending) return;
    const text = ta.value.trim();
    if (!text && !attach) return;
    const body = { text, image: attach, via };
    if (current === "new") {
      const pending = $("toInput").value.trim();
      if (/^[+\d\s()-]{3,}$/.test(pending)) { newTo.push({ name: "", number: pending }); $("toInput").value = ""; renderChips(); }
      if (!newTo.length) { toast("Add who to send to.", true); return; }
      body.to = newTo.map((t) => t.number);
      body.via = "sms";
    } else body.conv = current;
    sending = true; $("sendBtn").disabled = true;
    try {
      const r = await api("/api/send", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
      ta.value = ""; ta.oninput(); clearAttach();
      if (r.conv && r.conv !== current) { current = r.conv; $("newTo").classList.add("hidden"); }
      setTimeout(() => { loadMsgs(true).catch(() => {}); loadConvs().catch(() => {}); }, 900);
      setTimeout(() => { loadMsgs(false).catch(() => {}); }, 3500);
    } catch (e) { toast(e.message, true); }
    sending = false; $("sendBtn").disabled = false;
  }

  // ---- host messages (PC app) ----
  if (host) host.addEventListener("message", (e) => {
    let d = e.data; try { if (typeof d === "string") d = JSON.parse(d); } catch (x) {}
    if (d && d.type === "open" && d.conv) openConv(d.conv);
    if (d && d.type === "new") startNew();
  });
  document.addEventListener("keydown", (e) => { if (e.ctrlKey && e.key.toLowerCase() === "n") { e.preventDefault(); startNew(); } });

  // ---- live updates (long poll) ----
  let ver = -1, fails = 0, refreshTimer = null;
  function scheduleRefresh() {
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(() => { loadConvs().catch(() => {}); if (current && current !== "new") loadMsgs(false).catch(() => {}); }, 400);
  }
  function notify(ev) {
    const viewing = document.hasFocus() && current === ev.conv;
    if (viewing) return;
    unread.add(ev.conv); saveUnread();
    if (host) toHost({ type: "notify", title: ev.title, body: ev.body, conv: ev.conv });
    else if ("Notification" in window && Notification.permission === "granted") {
      const n = new Notification(ev.title, { body: ev.body }); n.onclick = () => { window.focus(); openConv(ev.conv); };
    }
  }
  async function poll() {
    while (true) {
      try {
        const ctrl = new AbortController();
        const to = setTimeout(() => ctrl.abort(), 35000);
        const r = await fetch("/api/events?since=" + ver, { headers: { "X-Token": token || "" }, signal: ctrl.signal });
        clearTimeout(to);
        if (r.status === 401) { showPair(); return; }
        const j = await r.json();
        if (fails > 0) { banner(null); scheduleRefresh(); toHost({ type: "online" }); }
        fails = 0;
        const first = ver < 0;
        ver = j.v;
        if (first) continue;
        let changed = false;
        for (const ev of j.events) {
          if (ev.type === "new") { notify(ev); changed = true; }
          else if (ev.type === "changed" || ev.type === "reset") changed = true;
          else if (ev.type === "sendfail") { toast("A " + (ev.kind || "text").toUpperCase() + " did not send. Check the phone's signal.", true); changed = true; }
        }
        if (changed) scheduleRefresh();
      } catch (e) {
        fails++;
        if (fails >= 2) { banner("Phone not reachable. Is it on home WiFi with TextBridge on? Retrying..."); toHost({ type: "lost" }); }
        await new Promise((r) => setTimeout(r, Math.min(10000, 1000 * fails)));
      }
    }
  }

  // ---- start ----
  async function start() {
    try {
      const hello = await (await fetch("/api/hello", { headers: { "X-Token": token || "" } })).json();
      $("phoneName").textContent = hello.phone ? hello.phone : "TextBridge";
      if (!hello.paired) { showPair(); return; }
    } catch (e) { banner("Phone not reachable. Retrying..."); setTimeout(start, 3000); return; }
    $("pair").classList.add("hidden"); $("app").classList.remove("hidden");
    toHost({ type: "token", token });
    if (!host && "Notification" in window && Notification.permission === "default") Notification.requestPermission();
    await loadConvs().catch((e) => toast(e.message, true));
    poll();
  }
  start();
})();
