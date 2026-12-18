/* Inyectado por la app Android en el HTML de la web, antes de cualquier otro script.
   1) Intercepta descargas <a download href="blob:|data:"> y las guarda en Descargas vía Made3DNative.
   2) Registra en logcat si el WebView expone WebGPU y WebGL2.
   3) Define window.showDirectoryPicker (carpeta del dispositivo) sobre el selector nativo de Android.
   4) Emite progreso real (0-100% y bytes reales) a window.__made3dNativeProgress con bloques rápidos. */
(function () {
  'use strict';
  var N = window.Made3DNative;
  if (!N || window.__made3dNativeShim) return;
  window.__made3dNativeShim = true;

  function log(m) { try { N.log(String(m)); } catch (e) {} }
  function tick() { return new Promise(function (r) { setTimeout(r, 0); }); }

  function emitProgress(kind, name, done, total) {
    try {
      var cb = window.__made3dNativeProgress;
      if (typeof cb !== 'function') return;
      var pct = total > 0 ? Math.max(0, Math.min(100, Math.round((done / total) * 100))) : 0;
      cb({ kind: kind, name: name || '', done: done, total: total, pct: pct });
    } catch (e) {}
  }

  // Bloques de 1.5 MB (múltiplo de 3 bytes) para acelerar transferencias grandes sin saturar JNI.
  var CHUNK = 3 * 524288;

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
    var total = blob.size || 0;
    var id = N.beginSave(name, blob.type || '');
    if (id < 0) throw new Error('beginSave');
    emitProgress('download', name, 0, total);
    var lastYield = Date.now();
    try {
      for (var off = 0; off < total; off += CHUNK) {
        var end = Math.min(off + CHUNK, total);
        var b64 = await readChunk(blob.slice(off, end));
        if (!N.appendSave(id, b64)) throw new Error('appendSave');
        emitProgress('download', name, end, total);
        if (Date.now() - lastYield >= 36 && end < total) {
          await tick();
          lastYield = Date.now();
        }
      }
      N.endSave(id, true);
      emitProgress('download', name, total, total);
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

  // ───────────── Carpeta del dispositivo: showDirectoryPicker + FileSystemDirectoryHandle ─────────────
  if (typeof N.pickFolder === 'function' && typeof N.fsList === 'function') {
    (function () {
      var READ_CHUNK = 3 * 699050; // ~2 MB (múltiplo de 3)

      function err(name, msg) {
        try { return new DOMException(msg || name, name); }
        catch (e) { var x = new Error(msg || name); x.name = name; return x; }
      }
      function jp(s) { try { return s == null ? null : JSON.parse(s); } catch (e) { return null; } }

      function b64ToBytes(s) {
        var bin = atob(s), n = bin.length, u = new Uint8Array(n);
        for (var i = 0; i < n; i++) u[i] = bin.charCodeAt(i);
        return u;
      }

      function mimeFromName(n) {
        var m = {
          glb: 'model/gltf-binary', gltf: 'model/gltf+json', zip: 'application/zip', json: 'application/json',
          png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp',
          mp4: 'video/mp4', webm: 'video/webm', txt: 'text/plain'
        };
        return m[String(n || '').split('.').pop().toLowerCase()] || '';
      }

      // Los handles solo tienen datos como propiedades propias (así IndexedDB puede guardarlos);
      // los métodos viven en el prototipo y se vuelven a montar con __made3dRehydrateHandle.
      function Base(kind, tree, id, name) {
        this.kind = kind;
        this.name = name;
        this.__m3dNative = 1;
        this._tree = tree;
        this._id = id;
      }
      function DirHandle(tree, id, name) { Base.call(this, 'directory', tree, id, name); }
      function FileHandle(tree, id, name) { Base.call(this, 'file', tree, id, name); }
      DirHandle.prototype = Object.create(Base.prototype);
      FileHandle.prototype = Object.create(Base.prototype);
      DirHandle.prototype.constructor = DirHandle;
      FileHandle.prototype.constructor = FileHandle;

      Base.prototype.isSameEntry = function (other) {
        return Promise.resolve(!!other && other._tree === this._tree && other._id === this._id);
      };
      Base.prototype.queryPermission = function () {
        var ok = false;
        try { ok = !!N.fsHasPermission(this._tree); } catch (e) {}
        return Promise.resolve(ok ? 'granted' : 'prompt');
      };
      Base.prototype.requestPermission = function () {
        var ok = false;
        try { ok = !!N.fsHasPermission(this._tree); } catch (e) {}
        return Promise.resolve(ok ? 'granted' : 'denied');
      };

      function make(tree, c) {
        return c.dir ? new DirHandle(tree, c.id, c.name) : new FileHandle(tree, c.id, c.name);
      }

      function getChild(self, name, dir, create) {
        return Promise.resolve().then(function () {
          name = String(name);
          if (!name || name === '.' || name === '..' || /[\/\\]/.test(name)) throw new TypeError('Nombre no válido: ' + name);
          var r = jp(N.fsGetOrCreate(self._tree, self._id, name, !!dir, !!create));
          if (!r || !r.ok) throw err((r && r.err) || 'NotAllowedError', 'No se pudo acceder a ' + name);
          return dir ? new DirHandle(self._tree, r.id, r.name || name) : new FileHandle(self._tree, r.id, r.name || name);
        });
      }

      DirHandle.prototype.getDirectoryHandle = function (name, opts) {
        return getChild(this, name, true, !!(opts && opts.create));
      };
      DirHandle.prototype.getFileHandle = function (name, opts) {
        return getChild(this, name, false, !!(opts && opts.create));
      };
      DirHandle.prototype.removeEntry = function (name) {
        var self = this;
        return Promise.resolve().then(function () {
          var r = jp(N.fsRemove(self._tree, self._id, String(name)));
          if (!r || !r.ok) {
            throw err((r && r.err) || 'NotAllowedError',
              'No se pudo borrar ' + name + (r && r.msg ? ' (' + r.msg + ')' : ''));
          }
        });
      };

      function listChildren(self) {
        var a = jp(N.fsList(self._tree, self._id));
        if (!Array.isArray(a)) throw err('NotAllowedError', 'No se pudo leer la carpeta');
        return a;
      }
      DirHandle.prototype.entries = async function* () {
        var list = listChildren(this);
        for (var i = 0; i < list.length; i++) yield [list[i].name, make(this._tree, list[i])];
      };
      DirHandle.prototype.keys = async function* () {
        var list = listChildren(this);
        for (var i = 0; i < list.length; i++) yield list[i].name;
      };
      DirHandle.prototype.values = async function* () {
        var list = listChildren(this);
        for (var i = 0; i < list.length; i++) yield make(this._tree, list[i]);
      };
      DirHandle.prototype[Symbol.asyncIterator] = DirHandle.prototype.entries;

      FileHandle.prototype.getFile = async function () {
        var parts = [], off = 0;
        var st = jp(N.fsStat(this._tree, this._id));
        var total = (st && st.size) || 0;
        var lastYield = Date.now();
        if (total > 1024 * 1024) emitProgress('read', this.name, 0, total);
        for (;;) {
          var b64 = N.fsRead(this._tree, this._id, off, READ_CHUNK);
          if (b64 == null) throw err('NotReadableError', 'No se pudo leer ' + this.name);
          if (!b64.length) break;
          var u8 = b64ToBytes(b64);
          parts.push(u8);
          off += u8.length;
          if (total > 1024 * 1024) emitProgress('read', this.name, Math.min(off, total), total);
          if (u8.length < READ_CHUNK) break;
          if (Date.now() - lastYield >= 36) {
            await tick();
            lastYield = Date.now();
          }
        }
        return new File(parts, this.name, {
          lastModified: (st && st.modified) || Date.now(),
          type: mimeFromName(this.name)
        });
      };

      function Writable(sid, name) {
        this._sid = sid;
        this._name = name || '';
        this._done = false;
        this._pos = 0;
        this._q = Promise.resolve();
      }
      Writable.prototype._toBlob = function (d) {
        if (typeof d === 'string') return new Blob([d]);
        if (d instanceof Blob) return d;
        if (d instanceof ArrayBuffer || ArrayBuffer.isView(d)) return new Blob([d]);
        throw new TypeError('Dato no válido para escribir');
      };
      Writable.prototype._write = async function (chunk) {
        if (this._done) throw err('InvalidStateError', 'El archivo ya está cerrado');
        var data = chunk;
        var isCmd = chunk && typeof chunk === 'object' && typeof chunk.type === 'string' &&
          !(chunk instanceof Blob) && !ArrayBuffer.isView(chunk) && !(chunk instanceof ArrayBuffer);
        if (isCmd) {
          if (chunk.type === 'seek') {
            if (chunk.position === this._pos) return;
            throw err('NotSupportedError', 'seek no soportado');
          }
          if (chunk.type !== 'write') throw err('NotSupportedError', chunk.type + ' no soportado');
          if (chunk.position != null && chunk.position !== this._pos) throw err('NotSupportedError', 'Escritura en posición no soportada');
          data = chunk.data;
        }
        var blob = this._toBlob(data);
        var total = blob.size || 0;
        var report = total > 512 * 1024;
        var lastYield = Date.now();
        if (report) emitProgress('write', this._name, 0, total);
        for (var off = 0; off < total; off += CHUNK) {
          var end = Math.min(off + CHUNK, total);
          var b64 = await readChunk(blob.slice(off, end));
          if (!N.fsWrite(this._sid, b64)) throw err('NotAllowedError', 'Falló la escritura');
          if (report) emitProgress('write', this._name, end, total);
          if (Date.now() - lastYield >= 36 && end < total) {
            await tick();
            lastYield = Date.now();
          }
        }
        this._pos += total;
      };
      Writable.prototype.write = function (chunk) {
        var self = this;
        var p = self._q.then(function () { return self._write(chunk); });
        self._q = p.catch(function () {});
        return p;
      };
      Writable.prototype.seek = function (pos) { return this.write({ type: 'seek', position: pos }); };
      Writable.prototype.close = function () {
        var self = this;
        return self._q.then(function () {
          if (self._done) return;
          self._done = true;
          if (!N.fsCloseWrite(self._sid)) throw err('NotAllowedError', 'No se pudo cerrar el archivo');
        });
      };
      Writable.prototype.abort = function () {
        var self = this;
        return self._q.then(function () {
          if (self._done) return;
          self._done = true;
          try { N.fsAbortWrite(self._sid); } catch (e) {}
        });
      };

      FileHandle.prototype.createWritable = function (opts) {
        var self = this;
        return Promise.resolve().then(function () {
          if (opts && opts.keepExistingData) throw err('NotSupportedError', 'keepExistingData no soportado');
          var sid = N.fsOpenWrite(self._tree, self._id);
          if (sid < 0) throw err('NotAllowedError', 'No se pudo abrir ' + self.name + ' para escribir');
          return new Writable(sid, self.name);
        });
      };

      // Handle guardado en IndexedDB (solo datos) → objeto con métodos otra vez.
      window.__made3dRehydrateHandle = function (o) {
        if (!o || !o.__m3dNative || !o._tree) return null;
        if (typeof o.getDirectoryHandle === 'function' || typeof o.getFile === 'function') return o;
        return o.kind === 'file' ? new FileHandle(o._tree, o._id, o.name) : new DirHandle(o._tree, o._id, o.name);
      };

      // Los resultados del selector se entregan a la ventana principal; el registro vive en window.top
      // porque la web puede estar dentro de un iframe del mismo origen.
      var T;
      try { T = window.top || window; } catch (e) { T = window; }
      if (!T.__m3dFolderPending) T.__m3dFolderPending = {};

      window.__made3dFolderResult = function (token, json) {
        var cb = T.__m3dFolderPending[token];
        if (!cb) return;
        delete T.__m3dFolderPending[token];
        cb(json);
      };

      window.showDirectoryPicker = function () {
        return new Promise(function (resolve, reject) {
          T.__m3dFolderSeq = (T.__m3dFolderSeq || 0) + 1;
          var token = T.__m3dFolderSeq;
          T.__m3dFolderPending[token] = function (json) {
            var r = jp(json);
            if (!r || !r.tree) reject(err('AbortError', 'No se eligió ninguna carpeta'));
            else resolve(new DirHandle(r.tree, r.id, r.name || 'Carpeta local'));
          };
          try {
            N.pickFolder(token);
          } catch (e) {
            delete T.__m3dFolderPending[token];
            reject(err('NotAllowedError', 'No se pudo abrir el selector de carpetas'));
          }
        });
      };
      log('showDirectoryPicker nativo listo');
    })();
  }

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