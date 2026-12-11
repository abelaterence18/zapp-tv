// Zapp · set up your TV from your phone.
// Everything is locked (AES-256-GCM) here on the phone with a key that only came from your TV's QR code.
// The key is in the part of the link after "#", which a browser never sends to any website.
// The locked package is handed to the TV through a public drop-off (ntfy.sh) under a random one-time name;
// nobody can open it without the key, and the TV takes only one package, only during its 10 minutes.
(function () {
  'use strict';
  var $ = function (id) { return document.getElementById(id); };
  var parts = (location.hash || '').replace(/^#/, '').split('.');
  // the key leaves the address bar at once (no history, no bookmarks, no screenshots of it)
  try { history.replaceState(null, '', location.pathname); } catch (e) {}
  var ok = parts.length === 4 && parts[0] === '1' && /^zapp[a-z2-7]{26}$/.test(parts[1]) && /^[A-Za-z0-9_-]{43}$/.test(parts[2]) && /^[fa]$/.test(parts[3]);
  if (!ok || !window.crypto || !crypto.subtle) { $('noCode').classList.remove('hidden'); return; }
  var topic = parts[1], keyB64 = parts[2], first = parts[3] === 'f';
  var type = 'x', guide = first ? 'provider' : 'same';

  function b64uDec(s) { s = s.replace(/-/g, '+').replace(/_/g, '/'); while (s.length % 4) s += '='; var b = atob(s), a = new Uint8Array(b.length); for (var i = 0; i < b.length; i++) a[i] = b.charCodeAt(i); return a; }
  function b64uEnc(a) { var s = ''; for (var i = 0; i < a.length; i++) s += String.fromCharCode(a[i]); return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); }
  var keyBytes = b64uDec(keyB64);

  $('form').classList.remove('hidden');
  if (!first) $('lead').textContent = 'Add a playlist to your TV from your phone';

  // ---- playlist type
  Array.prototype.forEach.call(document.querySelectorAll('.tab'), function (t) {
    t.addEventListener('click', function () {
      type = t.getAttribute('data-t');
      Array.prototype.forEach.call(document.querySelectorAll('.tab'), function (o) { o.classList.toggle('on', o === t); });
      $('xBox').classList.toggle('hidden', type !== 'x');
      $('mBox').classList.toggle('hidden', type !== 'm');
    });
  });
  $('eye').addEventListener('click', function () { var p = $('p'); var show = p.type === 'password'; p.type = show ? 'text' : 'password'; this.textContent = show ? 'Hide' : 'Show'; });

  // ---- TV Guide choices (a new TV: where the guide comes from; a further playlist: its own guide)
  var choices = first ? [
    ['provider', 'My Provider', 'The guide that comes with your playlist'],
    ['cloud', 'Zapp Cloud Guide', 'Ready-made in the cloud · updates in seconds · needs a key'],
    ['own', 'My Own Link', 'A guide link of your own (.xml or .xml.gz)']
  ] : [
    ['same', 'Same as my other playlists', 'Uses the TV Guide setting your TV already has'],
    ['provider', "This playlist's own guide", "The guide that comes with this playlist's login"],
    ['link', 'One particular guide link', 'A guide link just for this playlist']
  ];
  $('gTitle').textContent = first ? 'TV Guide' : 'TV Guide for this playlist';
  $('gSub').textContent = first ? 'Where your TV Guide comes from. You can change it later on the TV.' : 'Your other playlists keep their guide.';
  choices.forEach(function (c) {
    var b = document.createElement('button');
    b.type = 'button'; b.className = 'choice' + (c[0] === guide ? ' on' : ''); b.setAttribute('data-g', c[0]);
    var t = document.createElement('b'); t.textContent = c[1]; var s = document.createElement('small'); s.textContent = c[2];
    b.appendChild(t); b.appendChild(s);
    b.addEventListener('click', function () {
      guide = c[0];
      Array.prototype.forEach.call(document.querySelectorAll('.choice'), function (o) { o.classList.toggle('on', o === b); });
      $('keyBox').classList.toggle('hidden', guide !== 'cloud');
      $('linkBox').classList.toggle('hidden', guide !== 'own' && guide !== 'link');
    });
    $('choices').appendChild(b);
  });

  function val(id) { return $(id).value.trim(); }
  function isLink(u) { return /^https?:\/\/[^\s]+$/i.test(u); }
  function err(m) { $('err').textContent = m; if (m) $('err').scrollIntoView({ behavior: 'smooth', block: 'center' }); return false; }

  function collect() {
    var d = { v: 1, t: type, n: val('n') };
    if (type === 'x') {
      var s = val('s');
      if (!s || !val('u') || !$('p').value) return err('Please fill in server, username and password.');
      if (!/^https?:\/\//i.test(s)) s = 'http://' + s;
      if (!isLink(s)) return err('The server does not look right – for example http://example.com:8080');
      d.s = s; d.u = val('u'); d.p = $('p').value;
    } else {
      if (!isLink(val('m'))) return err('Please enter the M3U link – it starts with http:// or https://');
      if (val('e') && !isLink(val('e'))) return err('The TV Guide link does not look right.');
      d.m = val('m'); d.e = val('e');
    }
    d.g = guide;
    if (guide === 'cloud') {
      var k = val('k').toUpperCase().replace(/[^A-Z0-9]/g, '');
      if (!/^ZAPP[A-Z0-9]{20}$/.test(k)) return err('The Cloud Guide key is not complete – ZAPP and 4 groups of 5.');
      d.k = val('k').toUpperCase();
    }
    if (guide === 'own' || guide === 'link') {
      if (!isLink(val('l'))) return err('Please enter the guide link – it starts with http:// or https://');
      d.l = val('l');
    }
    return d;
  }

  $('form').addEventListener('submit', function (ev) {
    ev.preventDefault();
    err('');
    var d = collect(); if (!d) return;
    var btn = $('send'); btn.disabled = true; btn.textContent = 'Sending…';
    var iv = crypto.getRandomValues(new Uint8Array(12));
    var aad = new TextEncoder().encode('zapp-setup-v1|' + topic);
    crypto.subtle.importKey('raw', keyBytes, { name: 'AES-GCM' }, false, ['encrypt'])
      .then(function (key) { return crypto.subtle.encrypt({ name: 'AES-GCM', iv: iv, additionalData: aad, tagLength: 128 }, key, new TextEncoder().encode(JSON.stringify(d))); })
      .then(function (ct) {
        var c = new Uint8Array(ct), all = new Uint8Array(12 + c.length); all.set(iv, 0); all.set(c, 12);
        return fetch('https://ntfy.sh/' + topic + '?firebase=no', { method: 'POST', mode: 'no-cors', body: b64uEnc(all), credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer' });
      })
      .then(function (r) {
        // (the drop-off's answer cannot be read from this page; a refused or failed send ends up in catch below)
        if (r.type !== 'opaque' && !r.ok) throw new Error('HTTP ' + r.status);
        // nothing stays on the phone either
        ['s', 'u', 'p', 'm', 'e', 'k', 'l'].forEach(function (id) { $(id).value = ''; });
        $('form').classList.add('hidden'); $('done').classList.remove('hidden');
        window.scrollTo(0, 0);
      })
      .catch(function () {
        btn.disabled = false; btn.textContent = 'Send to my TV';
        err('Could not send – check the phone has internet and try again.');
      });
  });
})();
