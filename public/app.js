/* dentsu-qr — logique de l'app (web + APK Android) */
(function () {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const IS_NATIVE = !!(window.Capacitor && typeof window.Capacitor.isNativePlatform === 'function' && window.Capacitor.isNativePlatform());
  const Native = IS_NATIVE && window.Capacitor.Plugins ? window.Capacitor.Plugins.WifiQr : null;
  const STORE = 'dentsuqr.v1';
  const el = {
    viewHome: $('viewHome'), viewQr: $('viewQr'),
    netCard: $('netCard'), netState: $('netState'), netStateTxt: $('netStateTxt'),
    netHit: $('netHit'), netSsid: $('netSsid'), netBadge: $('netBadge'),
    netHelp: $('netHelp'), netHelpTxt: $('netHelpTxt'), netRetry: $('netRetry'),
    manualForm: $('manualForm'), manualTitle: $('manualTitle'), fSsid: $('fSsid'), fPw: $('fPw'), fPwEye: $('fPwEye'), fSec: $('fSec'),
    qrBack: $('qrBack'), qrSsid: $('qrSsid'), qrBadge: $('qrBadge'), qrCanvas: $('qrCanvas'), qrHint: $('qrHint'),
    pwBox: $('pwBox'), pwVal: $('pwVal'), pwCopy: $('pwCopy'),
    qrSave: $('qrSave'), qrShare: $('qrShare'),
    pwBackdrop: $('pwBackdrop'), pwSheetSsid: $('pwSheetSsid'), pwSheetSub: $('pwSheetSub'), pwInput: $('pwInput'), pwEye: $('pwEye'), pwCancel: $('pwCancel'), pwOk: $('pwOk'),
    shzBox: $('shzBox'), shzTitle: $('shzTitle'), shzTxt: $('shzTxt'), shzOpen: $('shzOpen'), shzInstall: $('shzInstall'), shzGrant: $('shzGrant'), sheetOr: $('sheetOr'),
    shotBox: $('shotBox'), shotPick: $('shotPick'), autoPick: $('autoPick'), advBox: $('advBox'), qrFile: $('qrFile'), pwField: $('pwField'),
    oldNote: $('oldNote'),
    menuBtn: $('menuBtn'), menuPanel: $('menuPanel'), menuScan: $('menuScan'), menuOld: $('menuOld'), menuShot: $('menuShot'),
    scanBackdrop: $('scanBackdrop'), scanType: $('scanType'), scanBody: $('scanBody'), scanClose: $('scanClose'), scanCopy: $('scanCopy'), scanOpen: $('scanOpen'),
    updateBar: $('updateBar'), updateTitle: $('updateTitle'), updateSub: $('updateSub'), updateGo: $('updateGo'), menuUpdate: $('menuUpdate'),
    toast: $('toast'),
  };
  const state = { ssid: '', pw: '', sec: 'WPA', native: false };

  const SHEET_SUB_DEFAULT = 'La lecture automatique n’a pas démarré. Tu peux réessayer, importer une capture, ou saisir le mot de passe si tu le connais.';
  const OLD_NOTE = 'Android 9 ou moins : si l’écran Wi-Fi n’a pas de bouton « Partager » ou QR, le téléphone ne peut pas montrer son mot de passe. Saisis-le une seule fois (demande-le à la personne qui gère le Wi-Fi) : dentsu-qr créera le QR et le gardera.';
  const OLD_TIMEOUT_NOTICE = 'Aucun QR trouvé. Ton téléphone (Android 9 ou moins) n’a peut-être pas de bouton « Partager » dans Wi-Fi : il ne peut alors pas montrer son mot de passe. Saisis-le une seule fois ci-dessous : dentsu-qr créera le QR et le gardera.';
  const TIMEOUT_NOTICE = 'Aucun QR trouvé à temps. Réessaie la lecture automatique, importe une capture, ou saisis le mot de passe si tu le connais.';

  let deviceSdk = 0;
  let lastAuth = null;
  let autoReadActive = false;
  let autoReadStartedAt = 0;
  let autoReadTimer = 0;
  let scanOpenUrl = '';
  let scanRaw = '';
  const SITE = 'https://qr-opasswortdapp.vercel.app/';
  let updateInfo = null;
  let updateBusy = false;
  let updateRetryAt = 0;

  let toastTimer = null;
  function toast(msg) {
    el.toast.textContent = msg;
    el.toast.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.toast.classList.remove('show'), 2400);
  }
  function loadStore() {
    try { return JSON.parse(localStorage.getItem(STORE) || '{}') || {}; } catch (e) { return {}; }
  }
  function savedPw(ssid) {
    const s = loadStore();
    return (s.nets && typeof s.nets[ssid] === 'string') ? s.nets[ssid] : null;
  }
  function savePw(ssid, pw) {
    try {
      const s = loadStore();
      s.nets = s.nets || {};
      if (pw) s.nets[ssid] = pw; else delete s.nets[ssid];
      localStorage.setItem(STORE, JSON.stringify(s));
    } catch (e) {}
  }

  // Format standard : WIFI:T:WPA;S:<ssid>;P:<mot de passe>;H:false;;
  function wifiPayload(ssid, pw, sec) {
    const esc = (v) => String(v).replace(/([\\;,:"])/g, '\\$1');
    const t = sec === 'nopass' ? 'nopass' : (sec === 'WEP' ? 'WEP' : 'WPA');
    let s = 'WIFI:T:' + t + ';S:' + esc(ssid) + ';';
    if (t !== 'nopass') s += 'P:' + esc(pw) + ';';
    s += 'H:false;;';
    return s;
  }

  // Lit un QR au format standard « WIFI:T:WPA;S:<ssid>;P:<mot de passe>;...;; »
  function parseWifiPayload(txt) {
    const s = String(txt || '').trim();
    if (!/^WIFI:/i.test(s)) return null;
    const body = s.slice(5);
    const parts = []; let cur = ''; let esc = false;
    for (let i = 0; i < body.length; i++) {
      const ch = body[i];
      if (esc) { cur += ch; esc = false; continue; }
      if (ch === '\\') { esc = true; continue; }
      if (ch === ';') { parts.push(cur); cur = ''; continue; }
      cur += ch;
    }
    if (cur) parts.push(cur);
    const o = {};
    for (let i = 0; i < parts.length; i++) {
      const p = parts[i]; const k = p.indexOf(':');
      if (k <= 0) continue;
      o[p.slice(0, k).toUpperCase()] = p.slice(k + 1);
    }
    if (!Object.prototype.hasOwnProperty.call(o, 'S')) return null;
    const t = String(o.T || 'WPA').toUpperCase();
    const sec = t === 'NOPASS' ? 'nopass' : (t === 'WEP' ? 'WEP' : 'WPA');
    return { ssid: o.S || '', pw: o.P || '', sec: sec };
  }

  // Décode le QR présent dans une image (capture d'écran) avec jsQR.
  async function decodeQrFromFile(file) {
    const dec = (typeof jsQR === 'function') ? jsQR : window.jsQR;
    if (typeof dec !== 'function') return { ok: false, error: 'Décodeur QR indisponible' };
    let img;
    try {
      img = await new Promise((res, rej) => {
        const url = URL.createObjectURL(file);
        const im = new Image();
        im.onload = () => { URL.revokeObjectURL(url); res(im); };
        im.onerror = () => { URL.revokeObjectURL(url); rej(new Error('image')); };
        im.src = url;
      });
    } catch (e) { return { ok: false, error: 'Image illisible' }; }
    const iw = img.naturalWidth || img.width, ih = img.naturalHeight || img.height;
    if (!iw || !ih) return { ok: false, error: 'Image illisible' };
    const cv = document.createElement('canvas');
    const ctx = cv.getContext('2d', { willReadFrequently: true });
    const scales = [1, 0.65, 0.4, 1.5, 0.25];
    for (let i = 0; i < scales.length; i++) {
      let w = Math.round(iw * scales[i]), h = Math.round(ih * scales[i]);
      const max = 2600;
      if (Math.max(w, h) > max) { const k = max / Math.max(w, h); w = Math.round(w * k); h = Math.round(h * k); }
      if (w < 60 || h < 60) continue;
      cv.width = w; cv.height = h;
      ctx.fillStyle = '#ffffff'; ctx.fillRect(0, 0, w, h);
      ctx.drawImage(img, 0, 0, w, h);
      try {
        const d = ctx.getImageData(0, 0, w, h);
        const r = dec(d.data, w, h, { inversionAttempts: 'attemptBoth' });
        if (r && r.data) return { ok: true, data: r.data };
      } catch (e) {}
    }
    return { ok: false, error: 'Aucun QR trouvé dans cette capture' };
  }

  function drawQr(text) {
    const cv = el.qrCanvas;
    if (typeof qrcode !== 'function') return false;
    if (qrcode.stringToBytesFuncs && qrcode.stringToBytesFuncs['UTF-8']) {
      qrcode.stringToBytes = qrcode.stringToBytesFuncs['UTF-8'];
    }
    const qr = qrcode(0, 'M');
    qr.addData(text, 'Byte');
    qr.make();
    const n = qr.getModuleCount();
    const quiet = 4;
    const total = n + quiet * 2;
    const px = Math.max(8, Math.round(620 / total));
    const size = total * px;
    cv.width = size;
    cv.height = size;
    const ctx = cv.getContext('2d');
    ctx.fillStyle = '#ffffff';
    ctx.fillRect(0, 0, size, size);
    ctx.fillStyle = '#000000';
    for (let r = 0; r < n; r++) {
      for (let c = 0; c < n; c++) {
        if (qr.isDark(r, c)) ctx.fillRect((c + quiet) * px, (r + quiet) * px, px, px);
      }
    }
    return true;
  }

  function showView(which) {
    el.viewHome.hidden = which !== 'home';
    el.viewQr.hidden = which !== 'qr';
    window.scrollTo(0, 0);
  }

  function showQr(ssid, pw, sec, isNativeNet) {
    state.ssid = ssid; state.pw = sec === 'nopass' ? '' : pw; state.sec = sec || 'WPA'; state.native = !!isNativeNet;
    const ok = drawQr(wifiPayload(state.ssid, state.pw, state.sec));
    if (!ok) { toast('Impossible de créer le QR'); return; }
    el.qrSsid.textContent = state.ssid;
    el.qrBadge.textContent = isNativeNet ? 'Connecté' : 'Réseau Wi-Fi';
    el.qrBadge.className = 'qr-badge' + (isNativeNet ? '' : ' off');
    el.qrCanvas.setAttribute('aria-label', 'QR code du Wi-Fi ' + state.ssid);
    el.qrHint.textContent = isNativeNet
      ? 'Ouvre l’appareil photo de l’autre téléphone et vise ce code : il se connecte tout seul.'
      : 'Scanne ce code avec l’appareil photo du téléphone à connecter.';
    if (state.sec === 'nopass') {
      el.pwVal.textContent = 'Aucun mot de passe';
      el.pwVal.classList.add('open');
      el.pwCopy.hidden = true;
    } else {
      el.pwVal.textContent = state.pw;
      el.pwVal.classList.remove('open');
      el.pwCopy.hidden = false;
    }
    showView('qr');
  }

  /* ---------- Mode APK : détection du Wi-Fi connecté ---------- */
  function netStateBusy(txt) {
    el.netState.hidden = false;
    el.netStateTxt.textContent = txt;
    el.netHit.hidden = true;
    el.netHelp.hidden = true;
  }
  function netStateHelp(msg) {
    el.netState.hidden = true;
    el.netHit.hidden = true;
    el.netHelp.hidden = false;
    el.netHelpTxt.textContent = msg;
  }
  function netStateShow(ssid) {
    el.netState.hidden = true;
    el.netHelp.hidden = true;
    el.netHit.hidden = false;
    el.netSsid.textContent = ssid;
  }

  const HELP = {
    permission: 'Autorise la localisation (« autoriser pendant l’utilisation ») puis active le GPS : Android exige ce réglage pour lire le nom du Wi-Fi.',
    location_off: 'Active la localisation (GPS) dans les réglages Android puis réessaie : sans elle, le nom du Wi-Fi n’est pas lisible.',
    wifi_off: 'Le Wi-Fi n’est pas activé. Active-le et connecte-toi à un réseau, puis réessaie.',
    no_wifi: 'Aucun Wi-Fi connecté pour le moment. Connecte le téléphone à un réseau puis réessaie.',
    unavailable: 'Impossible de lire le Wi-Fi sur cet appareil.',
  };

  async function detectWifi() {
    if (!Native) return;
    netStateBusy('Recherche du Wi-Fi connecté…');
    try {
      const res = await Native.getConnectedWifi();
      if (res && typeof res.sdk === 'number') deviceSdk = res.sdk;
      if (res && res.connected && res.ssid) { netStateShow(res.ssid); return; }
      netStateHelp(HELP[(res && res.reason) || 'unavailable'] || HELP.unavailable);
    } catch (e) {
      netStateHelp(HELP.unavailable);
    }
  }

  // Lecture automatique du mot de passe (téléphone rooté, ou Shizuku sans root).
  // Renvoie { pw, source, shizuku } — shizuku ∈ unavailable | needs_permission | granted | denied.
  async function fetchPassword(ssid) {
    if (!Native || typeof Native.getPassword !== 'function') return { pw: '', source: '', shizuku: 'unavailable', installed: false };
    try {
      const r = await Native.getPassword({ ssid: ssid });
      const installed = !!(r && r.shizukuInstalled);
      if (r && r.password) return { pw: r.password, source: r.source || 'auto', shizuku: r.shizuku || 'granted', installed: installed };
      return { pw: '', source: '', shizuku: (r && r.shizuku) || 'unavailable', installed: installed };
    } catch (e) { return { pw: '', source: '', shizuku: 'unavailable', installed: false }; }
  }

  // Affiche dans la feuille l'aide pour la lecture automatique selon l'état de Shizuku.
  // Shizuku retiré de l'app : aucune installation d'autre application n'est proposée.
  function renderShz() {
    if (el.advBox) el.advBox.hidden = true;
    if (el.shzBox) el.shzBox.hidden = true;
    if (el.shzInstall) el.shzInstall.hidden = true;
    if (el.shzOpen) el.shzOpen.hidden = true;
    if (el.shzGrant) el.shzGrant.hidden = true;
    el.shotBox.hidden = !Native;
    el.sheetOr.hidden = !Native;
    el.pwSheetSub.hidden = false;
    el.pwField.hidden = false;
  }

  function openPwSheet(ssid, current, shzState, installed, notice) {
    el.pwSheetSsid.textContent = ssid;
    el.pwInput.value = current || '';
    el.pwSheetSub.hidden = false;
    el.pwSheetSub.textContent = notice || SHEET_SUB_DEFAULT;
    const old = isOldAndroid();
    el.oldNote.hidden = !old;
    if (old) el.oldNote.textContent = OLD_NOTE;
    renderShz(shzState || 'unavailable', !!installed);
    el.pwBackdrop.hidden = false;
    setTimeout(() => { try { el.pwInput.focus(); } catch (e) {} }, 60);
  }
  function closePwSheet() { el.pwBackdrop.hidden = true; }

  // Lance la lecture automatique du QR « Partager le Wi-Fi » affiché par Android.
  // Renvoie true si la lecture démarre (ou si le QR a été récupéré entre-temps).
  function stopAutoReadFlag() {
    autoReadActive = false;
    clearTimeout(autoReadTimer);
    autoReadTimer = 0;
  }

  async function startAutoRead() {
    if (!Native || typeof Native.captureSystemQr !== 'function') return false;
    let res = null;
    try { res = await Native.captureSystemQr(); } catch (e) {}
    if (res && res.started) {
      autoReadActive = true;
      autoReadStartedAt = Date.now();
      closePwSheet();
      toast('Touche ton Wi-Fi puis « Partager » : dentsu-qr lit le QR');
      return true;
    }
    return false;
  }

  async function onNetClick() {
    const ssid = el.netSsid.textContent;
    if (!ssid) return;
    const known = savedPw(ssid);
    if (known != null) { showQr(ssid, known, 'WPA', true); return; }
    // 1) Lecture silencieuse : root, puis Shizuku (s'il est déjà actif).
    const r = await fetchPassword(ssid);
    lastAuth = r;
    if (r && r.pw) { savePw(ssid, r.pw); showQr(ssid, r.pw, 'WPA', true); return; }
    // 2) Lecture automatique du QR affiché par Android (aucun mot de passe à savoir).
    netStateBusy('Lecture du QR de ton Wi-Fi…');
    const started = await startAutoRead();
    netStateShow(ssid);
    if (started) return;
    // 3) Dernier recours : saisie manuelle / capture / Shizuku.
    openPwSheet(ssid, '', r ? r.shizuku : 'unavailable', r ? r.installed : false);
  }

  if (el.shzGrant) el.shzGrant.addEventListener('click', async () => {
    if (!Native || typeof Native.requestShizuku !== 'function') return;
    el.shzGrant.disabled = true;
    let st = 'unavailable';
    try {
      const r = await Native.requestShizuku();
      st = (r && r.state) || 'unavailable';
    } catch (e) { st = 'unavailable'; }
    el.shzGrant.disabled = false;
    if (st === 'granted') {
      const ssid = el.pwSheetSsid.textContent;
      const r = await fetchPassword(ssid);
      if (r && r.pw) { savePw(ssid, r.pw); closePwSheet(); showQr(ssid, r.pw, 'WPA', true); return; }
      renderShz('granted', true);
      return;
    }
    // État frais (Shizuku vient peut-être d'être installé / démarré).
    let info = { state: st, installed: false };
    try { if (typeof Native.shizukuStatus === 'function') info = await Native.shizukuStatus(); } catch (e) {}
    renderShz(info.state || st, !!info.installed);
  });
  // QR lu automatiquement par l'app (écran « Partager le Wi-Fi » d'Android) → on l'affiche.
  function handleSystemPayload(payload) {
    const info = parseWifiPayload(payload);
    if (!info || !info.ssid) return false;
    stopAutoReadFlag();
    if (info.sec !== 'nopass' && info.pw) savePw(info.ssid, info.pw);
    try { el.pwBackdrop.hidden = true; } catch (e) {}
    showQr(info.ssid, info.pw, info.sec, true);
    toast('QR récupéré : plus besoin de mot de passe');
    return true;
  }
  async function consumePendingSystemQr() {
    if (!Native || typeof Native.getPendingSystemQr !== 'function') return false;
    try {
      const r = await Native.getPendingSystemQr();
      if (r && r.payload) { handleSystemPayload(r.payload); return true; }
      if (r && r.timeout) {
        stopAutoReadFlag();
        const ssid = el.netSsid.textContent;
        if (ssid && savedPw(ssid) == null && el.pwBackdrop.hidden) {
          openPwSheet(ssid, '', (lastAuth && lastAuth.shizuku) || 'unavailable', !!(lastAuth && lastAuth.installed),
            isOldAndroid() ? OLD_TIMEOUT_NOTICE : TIMEOUT_NOTICE);
        }
        return true;
      }
    } catch (e) {}
    return false;
  }

  // L'utilisateur revient dans l'app : soit le QR est prêt, soit il est revenu sans QR
  // (téléphone sans écran « Partager ») → on arrête la lecture et on propose le repli.
  async function onAppVisible() {
    if (updateRetryAt && Date.now() - updateRetryAt > 1200) {
      updateRetryAt = 0;
      runUpdate();
    }
    const got = await consumePendingSystemQr();
    if (got || !autoReadActive) return;
    clearTimeout(autoReadTimer);
    const wait = Math.max(1400, 2800 - (Date.now() - autoReadStartedAt));
    autoReadTimer = setTimeout(async () => {
      autoReadTimer = 0;
      if (document.hidden || !autoReadActive) return;
      if (await consumePendingSystemQr()) return;
      if (document.hidden || !autoReadActive) return;
      stopAutoReadFlag();
      try { if (Native && typeof Native.stopSystemQr === 'function') await Native.stopSystemQr(); } catch (e) {}
      const ssid = el.netSsid.textContent;
      if (ssid && savedPw(ssid) == null && el.pwBackdrop.hidden) {
        openPwSheet(ssid, '', (lastAuth && lastAuth.shizuku) || 'unavailable', !!(lastAuth && lastAuth.installed),
          isOldAndroid() ? OLD_TIMEOUT_NOTICE : TIMEOUT_NOTICE);
      }
    }, wait);
  }

  el.autoPick.addEventListener('click', async () => {
    if (!Native || typeof Native.captureSystemQr !== 'function') { toast('Fonction disponible seulement dans l’APK'); return; }
    el.autoPick.disabled = true;
    const ok = await startAutoRead();
    el.autoPick.disabled = false;
    if (!ok) toast('Lecture automatique indisponible ou refusée : utilise la capture d’écran');
  });

  document.addEventListener('visibilitychange', () => { if (!document.hidden) onAppVisible(); });

  /* ---------- Menu 3 traits (haut à droite) ---------- */
  function closeMenu() {
    el.menuPanel.hidden = true;
    el.menuBtn.setAttribute('aria-expanded', 'false');
  }
  el.menuBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    const open = el.menuPanel.hidden;
    el.menuPanel.hidden = !open;
    el.menuBtn.setAttribute('aria-expanded', open ? 'true' : 'false');
  });
  document.addEventListener('click', (e) => {
    if (!el.menuPanel.hidden && !el.menuPanel.contains(e.target) && !el.menuBtn.contains(e.target)) closeMenu();
  });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') { closeMenu(); el.scanBackdrop.hidden = true; } });

  /* ---------- Fiche d'informations d'un QR scanné (n'importe quel QR) ---------- */
  function describeQr(text) {
    const raw = String(text || '').trim();
    const low = raw.toLowerCase();
    const lines = [];
    let type = 'Texte';
    let openUrl = '';
    if (/^https?:\/\//i.test(raw)) { type = 'Lien web'; openUrl = raw; }
    else if (low.indexOf('mailto:') === 0) { type = 'E-mail'; lines.push('Adresse : ' + raw.slice(7).split('?')[0]); openUrl = raw; }
    else if (low.indexOf('tel:') === 0) { type = 'Numéro de téléphone'; lines.push('Numéro : ' + raw.slice(4)); openUrl = raw; }
    else if (low.indexOf('smsto:') === 0 || low.indexOf('sms:') === 0) { type = 'SMS'; openUrl = raw; }
    else if (/^begin:vcard/i.test(raw)) {
      type = 'Contact';
      const pick = (re) => { const m = raw.match(re); return m ? m[1].trim() : ''; };
      const clean = (v) => v.replace(/\\,/g, ',').replace(/\\;/g, ';').replace(/\\n/gi, ' ');
      const fn = pick(/FN[^:]*:([^\r\n]+)/i);
      const org = pick(/ORG[^:]*:([^\r\n]+)/i);
      const tel = pick(/TEL[^:]*:([^\r\n]+)/i);
      const mail = pick(/EMAIL[^:]*:([^\r\n]+)/i);
      if (fn) lines.push('Nom : ' + clean(fn));
      if (org) lines.push('Organisation : ' + clean(org));
      if (tel) lines.push('Téléphone : ' + tel);
      if (mail) lines.push('E-mail : ' + mail);
    }
    else if (low.indexOf('geo:') === 0) { type = 'Position GPS'; openUrl = raw; }
    else if (low.indexOf('mecard:') === 0) { type = 'Contact'; }
    return { type: type, lines: lines, openUrl: openUrl, raw: raw };
  }

  function showScanInfo(text) {
    const info = describeQr(text);
    scanOpenUrl = info.openUrl;
    scanRaw = info.raw;
    el.scanType.textContent = info.type;
    el.scanBody.textContent = (info.lines.length ? info.lines.join('\n') + '\n\n' : '') + info.raw;
    el.scanOpen.hidden = !info.openUrl;
    el.scanBackdrop.hidden = false;
  }
  el.scanClose.addEventListener('click', () => { el.scanBackdrop.hidden = true; });
  el.scanCopy.addEventListener('click', async () => {
    const ok = await copyText(scanRaw);
    toast(ok ? 'Contenu copié' : 'Copie impossible');
  });
  el.scanOpen.addEventListener('click', () => {
    if (!scanOpenUrl) return;
    try { window.open(scanOpenUrl, '_blank'); } catch (e) {}
    toast('Ouverture…');
  });

  /* ---------- Scanner un QR avec l'appareil photo ---------- */
  async function scanAnyQr() {
    if (!Native || typeof Native.scanQrWithCamera !== 'function') { toast('Scanner disponible dans l’APK Android'); return; }
    let res = null;
    try { res = await Native.scanQrWithCamera(); } catch (e) {}
    if (!res || !res.text) {
      if (res && res.reason === 'permission') toast('Autorise l’appareil photo pour scanner un QR');
      return;
    }
    const text = res.text;
    // QR Wi-Fi → on l'affiche directement et on garde le mot de passe
    const wifi = parseWifiPayload(text);
    if (wifi && wifi.ssid) {
      stopAutoReadFlag();
      if (wifi.sec !== 'nopass' && wifi.pw) savePw(wifi.ssid, wifi.pw);
      try { el.pwBackdrop.hidden = true; } catch (e) {}
      showQr(wifi.ssid, wifi.pw, wifi.sec, true);
      toast('QR Wi-Fi scanné : mot de passe mémorisé');
      return;
    }
    showScanInfo(text);
  }

  el.menuScan.addEventListener('click', () => { closeMenu(); scanAnyQr(); });

  /* ---------- Mise à jour intégrée (vérifie le site, télécharge, installe) ---------- */
  async function checkForUpdate(manual) {
    if (!Native || typeof Native.getAppVersion !== 'function') {
      if (manual) toast('La mise à jour intégrée est disponible dans l’APK Android');
      return;
    }
    let local = { versionCode: 0, versionName: '' };
    try { local = (await Native.getAppVersion()) || local; } catch (e) {}
    let remote = null;
    try {
      const r = await fetch(SITE + 'version.json?t=' + Date.now(), { cache: 'no-store' });
      if (r && r.ok) remote = await r.json();
    } catch (e) {}
    if (!remote || !remote.versionCode) {
      if (manual) toast('Vérification impossible (vérifie ta connexion)');
      return;
    }
    if ((remote.versionCode | 0) > (local.versionCode | 0)) {
      updateInfo = remote;
      el.updateTitle.textContent = 'Mise à jour disponible : v' + (remote.versionName || '');
      el.updateSub.textContent = remote.notes || 'Touche « Mettre à jour » pour installer la nouvelle version.';
      el.updateBar.hidden = false;
      if (manual) toast('Nouvelle version trouvée : v' + (remote.versionName || ''));
      return;
    }
    el.updateBar.hidden = true;
    if (manual) toast('dentsu-qr est déjà à jour (v' + (local.versionName || '') + ')');
  }

  async function runUpdate() {
    if (!Native || typeof Native.downloadAndInstallUpdate !== 'function') { toast('Mise à jour disponible dans l’APK Android'); return; }
    if (updateBusy) return;
    updateBusy = true;
    el.updateGo.disabled = true;
    el.updateGo.textContent = 'Téléchargement…';
    let res = null;
    let err = '';
    try {
      const url = SITE + ((updateInfo && updateInfo.apk) ? updateInfo.apk : 'dentsu-qr.apk');
      res = await Native.downloadAndInstallUpdate({ url: url });
    } catch (e) { err = (e && e.message) || ''; }
    updateBusy = false;
    el.updateGo.disabled = false;
    el.updateGo.textContent = 'Mettre à jour';
    if (err) { toast('Téléchargement impossible : vérifie ta connexion'); return; }
    if (res && res.needsPermission) {
      updateRetryAt = Date.now();
      toast('Autorise « Installer des applications inconnues » pour dentsu-qr, puis reviens ici');
      return;
    }
    if (res && res.ready) {
      updateRetryAt = 0;
      toast('Touche « Installer » pour terminer la mise à jour');
    }
  }

  el.updateGo.addEventListener('click', runUpdate);
  el.menuUpdate.addEventListener('click', () => { closeMenu(); checkForUpdate(true); });
  if (Native && typeof Native.addListener === 'function') {
    try {
      Native.addListener('updateProgress', (ev) => {
        if (ev && typeof ev.pct === 'number' && updateBusy) el.updateGo.textContent = 'Téléchargement… ' + ev.pct + '%';
      });
    } catch (e) {}
  }

  el.menuShot.addEventListener('click', () => { closeMenu(); try { el.qrFile.click(); } catch (e) {} });
  el.menuOld.addEventListener('click', async () => {
    closeMenu();
    if (!Native) { toast('Disponible dans l’APK Android'); return; }
    try { if (typeof Native.stopSystemQr === 'function') await Native.stopSystemQr(); } catch (e) {}
    stopAutoReadFlag();
    const ssid = el.netSsid.textContent;
    if (!ssid) { toast('Connecte d’abord le téléphone au Wi-Fi'); return; }
    const known = savedPw(ssid);
    if (known != null) { showQr(ssid, known, 'WPA', true); return; }
    const r = await fetchPassword(ssid);
    lastAuth = r;
    if (r && r.pw) { savePw(ssid, r.pw); showQr(ssid, r.pw, 'WPA', true); return; }
    openPwSheet(ssid, '', r ? r.shizuku : 'unavailable', r ? r.installed : false,
      isOldAndroid() ? OLD_TIMEOUT_NOTICE : 'Ton téléphone ne partage peut-être pas le QR : essaie la lecture automatique, une capture, ou saisis le mot de passe une seule fois.');
  });

  el.shotPick.addEventListener('click', () => { try { el.qrFile.click(); } catch (e) {} });
  el.qrFile.addEventListener('change', async () => {
    const file = el.qrFile.files && el.qrFile.files[0];
    try { el.qrFile.value = ''; } catch (e) {}
    if (!file) return;
    toast('Lecture de la capture…');
    const res = await decodeQrFromFile(file);
    if (!res.ok) { toast(res.error || 'Aucun QR trouvé dans cette capture'); return; }
    const info = parseWifiPayload(res.data);
    if (!info) { toast('Ce QR n’est pas un QR Wi-Fi'); return; }
    const ssid = info.ssid || el.pwSheetSsid.textContent || '';
    if (!ssid) { toast('Nom du réseau introuvable dans le QR'); return; }
    if (info.sec !== 'nopass' && info.pw) savePw(ssid, info.pw);
    closePwSheet();
    showQr(ssid, info.pw, info.sec, true);
    toast('QR récupéré : plus besoin de mot de passe');
  });

  /* ---------- Mode web : formulaire manuel ---------- */
  el.manualForm.addEventListener('submit', (ev) => {
    ev.preventDefault();
    const ssid = el.fSsid.value.trim();
    const sec = el.fSec.value;
    const pw = el.fPw.value;
    if (!ssid) { toast('Entre le nom du réseau Wi-Fi'); el.fSsid.focus(); return; }
    if (sec !== 'nopass' && !pw) { toast('Entre le mot de passe du Wi-Fi'); el.fPw.focus(); return; }
    if (sec === 'WPA' && (pw.length < 8 || pw.length > 63)) { toast('Un mot de passe WPA fait 8 à 63 caractères'); el.fPw.focus(); return; }
    if (sec !== 'nopass') savePw(ssid, pw);
    showQr(ssid, pw, sec, false);
  });

  el.pwOk.addEventListener('click', () => {
    const ssid = el.pwSheetSsid.textContent;
    const pw = el.pwInput.value;
    if (!pw) { toast('Entre le mot de passe du Wi-Fi'); el.pwInput.focus(); return; }
    if (pw.length < 8 || pw.length > 63) { toast('Un mot de passe WPA fait 8 à 63 caractères'); el.pwInput.focus(); return; }
    savePw(ssid, pw);
    closePwSheet();
    showQr(ssid, pw, 'WPA', true);
  });
  el.pwInput.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') { ev.preventDefault(); el.pwOk.click(); } });
  el.pwCancel.addEventListener('click', closePwSheet);
  el.pwBackdrop.addEventListener('click', (ev) => { if (ev.target === el.pwBackdrop) closePwSheet(); });
  document.addEventListener('keydown', (ev) => { if (ev.key === 'Escape' && !el.pwBackdrop.hidden) closePwSheet(); });

  function bindEye(btn, input) {
    btn.addEventListener('click', () => {
      const show = input.type === 'password';
      input.type = show ? 'text' : 'password';
      btn.setAttribute('aria-pressed', String(show));
      btn.setAttribute('aria-label', show ? 'Masquer le mot de passe' : 'Afficher le mot de passe');
    });
  }
  bindEye(el.fPwEye, el.fPw);
  bindEye(el.pwEye, el.pwInput);

  async function copyText(txt) {
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) { await navigator.clipboard.writeText(txt); return true; }
    } catch (e) {}
    try {
      const ta = document.createElement('textarea');
      ta.value = txt; ta.setAttribute('readonly', ''); ta.style.position = 'fixed'; ta.style.opacity = '0';
      document.body.appendChild(ta); ta.select(); ta.setSelectionRange(0, 9999);
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      return ok;
    } catch (e) { return false; }
  }
  el.pwCopy.addEventListener('click', async () => {
    const ok = await copyText(state.pw);
    toast(ok ? 'Mot de passe copié' : 'Copie impossible');
  });

  function safeName(ssid) {
    return String(ssid).replace(/[^\p{L}\p{N}_-]+/gu, '-').replace(/^-+|-+$/g, '').slice(0, 40) || 'wifi';
  }
  function canvasToBase64() {
    return el.qrCanvas.toDataURL('image/png').split(',')[1] || '';
  }
  el.qrSave.addEventListener('click', async () => {
    const fileName = 'qrcode-wifi-' + safeName(state.ssid) + '.png';
    if (Native && typeof Native.saveImage === 'function') {
      try {
        const r = await Native.saveImage({ base64: canvasToBase64(), fileName: fileName });
        toast(r && r.path ? 'Image enregistrée : ' + r.path : 'Image enregistrée dans Images');
      } catch (e) { toast('Enregistrement impossible'); }
      return;
    }
    el.qrCanvas.toBlob((blob) => {
      if (!blob) { toast('Enregistrement impossible'); return; }
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url; a.download = fileName;
      document.body.appendChild(a); a.click(); document.body.removeChild(a);
      setTimeout(() => URL.revokeObjectURL(url), 1500);
      toast('Image enregistrée');
    }, 'image/png');
  });

  el.qrShare.addEventListener('click', async () => {
    const text = state.sec === 'nopass'
      ? 'Wi-Fi : ' + state.ssid + ' (sans mot de passe)'
      : 'Wi-Fi : ' + state.ssid + ' — Mot de passe : ' + state.pw;
    try {
      if (navigator.share) {
        const blob = await new Promise((res) => el.qrCanvas.toBlob(res, 'image/png'));
        const file = blob ? new File([blob], 'qrcode-wifi-' + safeName(state.ssid) + '.png', { type: 'image/png' }) : null;
        if (file && navigator.canShare && navigator.canShare({ files: [file] })) {
          await navigator.share({ files: [file], title: 'Wi-Fi ' + state.ssid, text: text });
        } else {
          await navigator.share({ title: 'Wi-Fi ' + state.ssid, text: text });
        }
        return;
      }
    } catch (e) {
      if (e && e.name === 'AbortError') return;
    }
    const ok = await copyText(text);
    toast(ok ? 'Code Wi-Fi copié (SSID + mot de passe)' : 'Partage indisponible');
  });

  el.qrBack.addEventListener('click', () => showView('home'));

  function init() {
    document.body.classList.toggle('native', IS_NATIVE);
    if (IS_NATIVE) {
      el.netCard.hidden = false;
      el.manualForm.hidden = true;
      el.netRetry.addEventListener('click', detectWifi);
      el.netHit.addEventListener('click', onNetClick);
      try {
        if (typeof Native.addListener === 'function') {
          Native.addListener('systemQr', () => { consumePendingSystemQr(); });
        }
      } catch (e) {}
      consumePendingSystemQr();
      detectWifi();
      checkForUpdate(false);
    } else {
      el.manualForm.hidden = false;
      el.netCard.hidden = true;
      try {
        const s = loadStore();
        const ssids = s.nets ? Object.keys(s.nets) : [];
        if (ssids.length === 1) { el.fSsid.value = ssids[0]; el.fPw.value = s.nets[ssids[0]] || ''; }
      } catch (e) {}
    }
  }
  init();

  window.dentsuQr = {
    wifiPayload: wifiPayload, parseWifiPayload: parseWifiPayload, decodeQrFromFile: decodeQrFromFile,
    describeQr: describeQr, checkForUpdate: checkForUpdate, showQr: showQr, showView: showView
  };
})();
