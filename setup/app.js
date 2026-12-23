// Zapp · set up your TV from your phone.
// Everything is locked (AES-256-GCM) here on the phone with a key that only came from your TV's QR code.
// The key is in the part of the link after "#", which a browser never sends to any website.
// The locked package is handed to the TV through public drop-offs (ntfy servers) under a random one-time name;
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
  var type = 'x', guide = 'provider';

  function b64uDec(s) { s = s.replace(/-/g, '+').replace(/_/g, '/'); while (s.length % 4) s += '='; var b = atob(s), a = new Uint8Array(b.length); for (var i = 0; i < b.length; i++) a[i] = b.charCodeAt(i); return a; }
  function b64uEnc(a) { var s = ''; for (var i = 0; i < a.length; i++) s += String.fromCharCode(a[i]); return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, ''); }
  var keyBytes = b64uDec(keyB64);

  $('form').classList.remove('hidden');
  if (!first) $('head').textContent = 'Add a Playlist';

  // ---- playlist type
  Array.prototype.forEach.call(document.querySelectorAll('.seg:not(.three) button'), function (t) {
    t.addEventListener('click', function () {
      type = t.getAttribute('data-t');
      Array.prototype.forEach.call(document.querySelectorAll('.seg:not(.three) button'), function (o) { o.classList.toggle('on', o === t); });
      $('xBox').classList.toggle('hidden', type !== 'x');
      $('mBox').classList.toggle('hidden', type !== 'm');
    });
  });
  $('eye').addEventListener('click', function () { var p = $('p'); var show = p.type === 'password'; p.type = show ? 'text' : 'password'; this.classList.toggle('on', show); });

  // ---- TV Guide (a new TV: where the guide comes from; a further playlist: its own guide)
  // the same three choices everywhere: the playlist's provider, a custom link, or the Zapp Cloud Guide
  var choices = [
    ['provider', 'Provider', first ? 'Supplied with your playlist' : 'Supplied with this playlist'],
    ['own', 'Custom URL', 'Your own XMLTV guide link'],
    ['cloud', 'Zapp Cloud', first ? 'Updates in seconds · needs your code' : 'Your Zapp Cloud Guide']
  ];
  $('gTitle').textContent = first ? 'TV Guide' : 'TV Guide For This Playlist';
  function pick(id) {
    guide = id;
    choices.forEach(function (c) { if (c[0] === id) $('gHint').textContent = c[2]; });
    Array.prototype.forEach.call(document.querySelectorAll('#choices button'), function (o) { o.classList.toggle('on', o.getAttribute('data-g') === id); o.setAttribute('aria-checked', o.getAttribute('data-g') === id); });
    $('keyBox').classList.toggle('hidden', id !== 'cloud');
    $('linkBox').classList.toggle('hidden', id !== 'own');
    $('abc').classList.toggle('hidden', id !== 'cloud');
    $('keyOpt').classList.toggle('hidden', first);
  }
  choices.forEach(function (c) {
    var b = document.createElement('button');
    b.type = 'button'; b.setAttribute('data-g', c[0]); b.setAttribute('role', 'radio'); b.textContent = c[1];
    b.addEventListener('click', function () { pick(c[0]); });
    $('choices').appendChild(b);
  });
  pick(guide);

  // 10 numbers by default (number pad); the long codes handed out before need the letters
  $('abc').addEventListener('click', function () {
    var k = $('k'), letters = k.getAttribute('inputmode') === 'numeric';
    k.value = ''; k.setAttribute('inputmode', letters ? 'text' : 'numeric');
    k.placeholder = letters ? 'ZAPP-XXXXX-XXXXX-XXXXX-XXXXX' : '10 numbers';
    this.textContent = letters ? 'My code is 10 numbers' : 'My code starts with ZAPP';
    k.focus();
  });

  function val(id) { return $(id).value.trim(); }
  function isLink(u) { return /^https?:\/\/[^\s]+$/i.test(u); }
  function err(m) { $('err').textContent = m; if (m) $('err').scrollIntoView({ behavior: 'smooth', block: 'center' }); return false; }

  function collect() {
    var d = { v: 1, t: type, n: val('n') };
    if (type === 'x') {
      var s = val('s');
      if (!s || !val('u') || !$('p').value) return err('Enter your server URL, username and password.');
      if (!/^https?:\/\//i.test(s)) s = 'http://' + s;
      if (!isLink(s)) return err('Check the server URL, e.g. http://server.com:8080');
      d.s = s; d.u = val('u'); d.p = $('p').value;
    } else {
      if (!isLink(val('m'))) return err('Enter a valid M3U URL starting with http:// or https://');
      if (val('e') && !isLink(val('e'))) return err('Check the EPG URL – it must start with http:// or https://');
      d.m = val('m'); d.e = val('e');
    }
    d.g = guide;
    if (guide === 'cloud') {
      var k = val('k').toUpperCase().replace(/[^A-Z0-9]/g, '');
      // a TV that already has a playlist usually has the code already: then it may stay empty
      if (k || first) {
        if (/^[0-9]{10}$/.test(k)) d.k = k;
        else if (/^ZAPP[A-Z0-9]{20}$/.test(k)) d.k = val('k').toUpperCase();
        else return err(/[A-Z]/.test(k) ? 'Enter the full code: ZAPP and 4 groups of 5.' : 'The Zapp Cloud Code has 10 numbers.');
      }
    }
    if (guide === 'own') {
      if (!isLink(val('l'))) return err('Enter a valid guide URL starting with http:// or https://');
      d.l = val('l');
    }
    return d;
  }

  // the same locked package goes to every drop-off; one that takes it is enough (the TV listens to all of them)
  var RELAYS = ['https://ntfy.sh/', 'https://ntfy.adminforge.de/', 'https://ntfy.envs.net/'];
  function post(url, body, mode) {
    var o = { method: 'POST', mode: mode, body: body, credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer' }, t;
    if (window.AbortController) { var a = new AbortController(); o.signal = a.signal; t = setTimeout(function () { a.abort(); }, 12000); }
    return fetch(url, o).then(function (r) { clearTimeout(t); return r; }, function (e) { clearTimeout(t); throw e; });
  }
  function dropOff(body) {
    return new Promise(function (done, fail) {
      var open = RELAYS.length, maybe = false;
      function end() { if (--open === 0) { if (maybe) done(); else fail(new Error('not sent')); } }
      RELAYS.forEach(function (base) {
        var url = base + topic + '?firebase=no';
        post(url, body, 'cors').then(function (r) { if (r.ok) done(); end(); }, function () {
          // its answer may not be readable from this page: send it without reading the answer
          return post(url, body, 'no-cors').then(function () { maybe = true; end(); }, end);
        });
      });
    });
  }

  $('form').addEventListener('submit', function (ev) {
    ev.preventDefault();
    err('');
    var d = collect(); if (!d) return;
    var btn = $('send'); btn.disabled = true; btn.textContent = 'Sending Securely…';
    var iv = crypto.getRandomValues(new Uint8Array(12));
    var aad = new TextEncoder().encode('zapp-setup-v1|' + topic);
    crypto.subtle.importKey('raw', keyBytes, { name: 'AES-GCM' }, false, ['encrypt'])
      .then(function (key) { return crypto.subtle.encrypt({ name: 'AES-GCM', iv: iv, additionalData: aad, tagLength: 128 }, key, new TextEncoder().encode(JSON.stringify(d))); })
      .then(function (ct) {
        var c = new Uint8Array(ct), all = new Uint8Array(12 + c.length); all.set(iv, 0); all.set(c, 12);
        return dropOff(b64uEnc(all));
      })
      .then(function () {
        // nothing stays on the phone either
        ['s', 'u', 'p', 'm', 'e', 'k', 'l'].forEach(function (id) { $(id).value = ''; });
        $('form').classList.add('hidden'); $('done').classList.remove('hidden');
        window.scrollTo(0, 0);
      })
      .catch(function () {
        btn.disabled = false; btn.textContent = 'Send To TV';
        err('Couldn’t send. Check your phone’s internet connection and try again.');
      });
  });
})();
