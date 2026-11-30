/* Mi Producción – puente con Android (se inyecta solo dentro del APK). */
(function () {
  var A = window.AndroidApp;
  if (!A || window.__androidBridgeReady) return;
  window.__androidBridgeReady = true;

  // Recordar los Blob detrás de cada blob: URL para poder guardarlos aunque se revoquen.
  var blobs = {};
  var origCreate = URL.createObjectURL;
  URL.createObjectURL = function (o) {
    var u = origCreate.apply(URL, arguments);
    try { if (o instanceof Blob) blobs[u] = o; } catch (e) {}
    return u;
  };
  var origRevoke = URL.revokeObjectURL;
  URL.revokeObjectURL = function (u) {
    setTimeout(function () { delete blobs[u]; }, 120000);
    return origRevoke.apply(URL, arguments);
  };

  function sendBlob(b, name) {
    var id = A.beginFile(name);
    if (!id) { A.toast('No se pudo guardar el archivo'); return; }
    var CH = 768 * 1024; // múltiplo de 3 → base64 sin relleno intermedio
    var off = 0;
    function next() {
      if (off >= b.size) { A.endFile(id, name, b.type || guessType(name)); return; }
      var r = new FileReader();
      r.onload = function () {
        var s = r.result, i = s.indexOf(',');
        if (!A.appendChunk(id, s.slice(i + 1))) { A.toast('Error al guardar el archivo'); return; }
        off += CH; next();
      };
      r.onerror = function () { A.toast('Error al leer el archivo'); };
      r.readAsDataURL(b.slice(off, off + CH));
    }
    next();
  }
  function guessType(n) {
    n = (n || '').toLowerCase();
    if (/\.json$/.test(n)) return 'application/json';
    if (/\.pdf$/.test(n)) return 'application/pdf';
    if (/\.csv$/.test(n)) return 'text/csv';
    if (/\.txt$/.test(n)) return 'text/plain';
    if (/\.html?$/.test(n)) return 'text/html';
    if (/\.jpe?g$/.test(n)) return 'image/jpeg';
    if (/\.png$/.test(n)) return 'image/png';
    return 'application/octet-stream';
  }
  window.__androidSave = function (href, name) {
    name = name || 'archivo';
    var p = blobs[href] ? Promise.resolve(blobs[href]) : fetch(href).then(function (r) { return r.blob(); });
    p.then(function (b) { sendBlob(b, name); })
     .catch(function (e) { A.toast('No se pudo guardar: ' + e); });
  };

  function handleAnchor(a) {
    if (!a || !a.getAttribute) return false;
    var h = a.href || '';
    if (a.hasAttribute('download') && /^(blob:|data:)/.test(h)) {
      window.__androidSave(h, a.getAttribute('download') || 'archivo');
      return true;
    }
    return false;
  }
  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (handleAnchor(this)) return;
    return origClick.apply(this, arguments);
  };
  var origDispatch = HTMLAnchorElement.prototype.dispatchEvent;
  HTMLAnchorElement.prototype.dispatchEvent = function (ev) {
    if (ev && ev.type === 'click' && !this.isConnected && handleAnchor(this)) return false;
    return origDispatch.apply(this, arguments);
  };
  document.addEventListener('click', function (e) {
    var a = e.target && e.target.closest ? e.target.closest('a') : null;
    if (a && handleAnchor(a)) { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);

  // Botón "atrás" de Android: cerrar la cámara o la ventana abierta.
  window.__androidBack = function () {
    var cv = document.getElementById('camView');
    if (cv && !cv.classList.contains('hide')) { document.getElementById('camCerrar').click(); return true; }
    var ms = document.querySelectorAll('.modal.on');
    if (!ms.length) return false;
    var m = ms[ms.length - 1];
    var no = m.querySelector('#cNo, #mTareaX, #sX, #visorX');
    if (no) no.click(); else m.classList.remove('on');
    return true;
  };

  // Imprimir / Guardar como PDF → diálogo de impresión de Android.
  window.print = function () { A.print(document.title || 'Mi Producción'); };

  // Copiar al portapapeles.
  function copyText(t) { A.copy(String(t)); return Promise.resolve(); }
  try {
    if (!navigator.clipboard) Object.defineProperty(navigator, 'clipboard', { value: {}, configurable: true });
    navigator.clipboard.writeText = copyText;
  } catch (e) {}
  var origExec = document.execCommand;
  document.execCommand = function (cmd) {
    if (String(cmd).toLowerCase() === 'copy') {
      var sel = '';
      var el = document.activeElement;
      if (el && (el.tagName === 'TEXTAREA' || el.tagName === 'INPUT') && typeof el.selectionStart === 'number') {
        sel = el.value.substring(el.selectionStart, el.selectionEnd);
      } else if (window.getSelection) sel = String(window.getSelection());
      if (sel) { A.copy(sel); return true; }
    }
    return origExec.apply(document, arguments);
  };

  // Compartir (texto o archivos).
  navigator.share = function (d) {
    d = d || {};
    if (d.files && d.files.length) {
      for (var i = 0; i < d.files.length; i++) sendBlob(d.files[i], d.files[i].name || 'archivo');
      return Promise.resolve();
    }
    var t = [d.text, d.url].filter(Boolean).join('\n');
    A.shareText(d.title || '', t);
    return Promise.resolve();
  };
  navigator.canShare = function () { return true; };
})();
