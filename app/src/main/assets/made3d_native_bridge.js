/* Inyectado por la app Android en el HTML de la web, antes de cualquier otro script.
   1) Intercepta descargas <a download href="blob:|data:"> y las guarda en Descargas vía Made3DNative.
   2) Registra en logcat si el WebView expone WebGPU y WebGL2. */
(function () {
  'use strict';
  var N = window.Made3DNative;
  if (!N || window.__made3dNativeShim) return;
  window.__made3dNativeShim = true;

  function log(m) { try { N.log(String(m)); } catch (e) {} }

  var CHUNK = 3 * 262144; // múltiplo de 3 bytes: cada trozo en base64 es independiente

  function safeName(n) {
    n = String(n || '').replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').trim();
    return n || ('made3d-' + Date.now());
  }

  function extFromMime(m) {
    var map = {
      'model/gltf-binary': '.glb', 'model/gltf+json': '.gltf', 'application/zip': '.zip',
      'image/png': '.png', 'image/jpeg': '.jpg', 'image/webp': '.webp', 'video/mp4': '.mp4',
      'video/webm': '.webm', 'application/json': '.json', 'text/plain': '.txt'
    };
    return map[String(m || '').split(';')[0]] || '';
  }

  function readChunk(blob) {
    return new Promise(function (resolve, reject) {
      var r = new FileReader();
      r.onload = function () { var s = String(r.result); resolve(s.slice(s.indexOf(',') + 1)); };
      r.onerror = function () { reject(r.error || new Error('lectura')); };
      r.readAsDataURL(blob);
    });
  }

  async function saveBlob(blob, name) {
    var id = N.beginSave(name, blob.type || '');
    if (id < 0) throw new Error('beginSave');
    try {
      for (var off = 0; off < blob.size; off += CHUNK) {
        var b64 = await readChunk(blob.slice(off, Math.min(off + CHUNK, blob.size)));
        if (!N.appendSave(id, b64)) throw new Error('appendSave');
      }
      N.endSave(id, true);
    } catch (e) {
      try { N.endSave(id, false); } catch (e2) {}
      throw e;
    }
  }

  async function saveFromUrl(url, name) {
    var res = await fetch(url);
    var blob = await res.blob();
    name = safeName(name);
    if (!/\.[A-Za-z0-9]{1,6}$/.test(name)) name += extFromMime(blob.type);
    await saveBlob(blob, name);
  }
  window.__made3dSaveFromUrl = function (url, name) {
    saveFromUrl(url, name).catch(function (e) { log('save error: ' + e); });
  };

  function hookable(a) {
    return a && a.hasAttribute && a.hasAttribute('download') && /^(blob:|data:)/i.test(a.href || '');
  }

  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (hookable(this)) {
      window.__made3dSaveFromUrl(this.href, this.getAttribute('download'));
      return;
    }
    return origClick.apply(this, arguments);
  };

  document.addEventListener('click', function (e) {
    var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
    if (a && hookable(a)) {
      e.preventDefault();
      e.stopPropagation();
      window.__made3dSaveFromUrl(a.href, a.getAttribute('download'));
    }
  }, true);

  async function probe() {
    var out = { gpu: !!navigator.gpu, webgl2: false, adapter: null };
    try { out.webgl2 = !!document.createElement('canvas').getContext('webgl2'); } catch (e) {}
    if (navigator.gpu) {
      try { var a = await navigator.gpu.requestAdapter(); out.adapter = a ? 'ok' : 'null'; }
      catch (e) { out.adapter = 'error: ' + e; }
    }
    log('PROBE ' + JSON.stringify(out));
  }
  window.addEventListener('load', function () { setTimeout(probe, 3000); });
})();