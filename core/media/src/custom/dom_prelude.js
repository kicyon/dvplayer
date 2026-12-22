// DVPlayer 自定义源宿主前导：不执行网页脚本的 HTML 解析、CSS 选择器与基础 Web API。
// 由 core/media/src/custom/dom.rs 嵌入；只在 QuickJS 沙箱内运行，不访问网络或文件。
(function () {
  'use strict';
  if (globalThis.__dvDomInstalled) return;
  globalThis.__dvDomInstalled = true;

  // —— 基础编码 / URL ——
  const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  if (typeof globalThis.btoa !== 'function') {
    globalThis.btoa = function (input) {
      const s = String(input);
      let out = '';
      for (let i = 0; i < s.length; i += 3) {
        const a = s.charCodeAt(i) & 0xff;
        const b = i + 1 < s.length ? s.charCodeAt(i + 1) & 0xff : 0;
        const c = i + 2 < s.length ? s.charCodeAt(i + 2) & 0xff : 0;
        const n = (a << 16) | (b << 8) | c;
        out += B64[(n >>> 18) & 63] + B64[(n >>> 12) & 63] +
          (i + 1 < s.length ? B64[(n >>> 6) & 63] : '=') +
          (i + 2 < s.length ? B64[n & 63] : '=');
      }
      return out;
    };
  }
  if (typeof globalThis.atob !== 'function') {
    globalThis.atob = function (input) {
      let s = String(input).replace(/\s+/g, '');
      if (!/^[A-Za-z0-9+/]*={0,2}$/.test(s)) {
        const err = new Error('InvalidCharacterError');
        err.name = 'InvalidCharacterError';
        throw err;
      }
      let out = '';
      let buf = 0, bits = 0;
      for (let i = 0; i < s.length; i++) {
        const ch = s.charAt(i);
        if (ch === '=') break;
        const v = B64.indexOf(ch);
        if (v < 0) continue;
        buf = (buf << 6) | v;
        bits += 6;
        if (bits >= 8) { bits -= 8; out += String.fromCharCode((buf >>> bits) & 0xff); }
      }
      return out;
    };
  }

  function resolveUrlText(input, base) {
    let text = String(input == null ? '' : input).trim();
    if (!base) return text;
    if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(text)) return text;
    const b = String(base);
    const m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)(\/\/[^/?#]*)?([^?#]*)(\?[^#]*)?(#.*)?$/.exec(b);
    if (!m) return text;
    const proto = m[1], host = m[2] || '', path = m[3] || '/', query = m[4] || '';
    if (text.startsWith('//')) return proto + text;
    if (text.startsWith('/')) return proto + host + text;
    if (text.startsWith('?')) return proto + host + path + text;
    if (text.startsWith('#')) return proto + host + path + query + text;
    const dir = path.slice(0, path.lastIndexOf('/') + 1) || '/';
    let joined = dir + text;
    const segs = joined.split('/');
    const norm = [];
    for (const seg of segs) {
      if (seg === '..') norm.pop();
      else if (seg !== '.' && seg !== '') norm.push(seg);
    }
    return proto + host + '/' + norm.join('/');
  }
  if (typeof globalThis.URL !== 'function') {
    class DvURL {
      constructor(input, base) {
        const text = resolveUrlText(input, base);
        const m = /^([a-zA-Z][a-zA-Z0-9+.-]*):(?:\/\/([^/?#]*))?([^?#]*)(\?[^#]*)?(#.*)?$/.exec(text);
        if (!m) { const e = new TypeError('Invalid URL'); throw e; }
        this.protocol = m[1].toLowerCase();
        this._authority = m[2] || '';
        this.pathname = m[3] || '/';
        this.search = m[4] || '';
        this.hash = m[5] || '';
        const auth = this._authority;
        const at = auth.lastIndexOf('@');
        const userinfo = at >= 0 ? auth.slice(0, at) : '';
        const hostport = at >= 0 ? auth.slice(at + 1) : auth;
        if (userinfo) {
          const u = userinfo.split(':', 1)[0];
          this.username = u;
          this.password = userinfo.includes(':') ? userinfo.slice(userinfo.indexOf(':') + 1) : '';
        } else { this.username = ''; this.password = ''; }
        if (hostport.startsWith('[')) {
          const end = hostport.indexOf(']');
          this.hostname = end >= 0 ? hostport.slice(0, end + 1) : hostport;
          this.port = end >= 0 && hostport[end + 1] === ':' ? hostport.slice(end + 2) : '';
        } else {
          const colon = hostport.lastIndexOf(':');
          if (colon >= 0 && /^\d*$/.test(hostport.slice(colon + 1))) {
            this.hostname = hostport.slice(0, colon);
            this.port = hostport.slice(colon + 1);
          } else { this.hostname = hostport; this.port = ''; }
        }
        this.host = this.port ? this.hostname + ':' + this.port : this.hostname;
        this.origin = this.protocol === 'http:' || this.protocol === 'https:' ? this.protocol + '//' + this.host : 'null';
      }
      get href() {
        let out = this.protocol + (this._authority || this.host ? '//' + (this.username ? this.username + (this.password ? ':' + this.password : '') + '@' : '') + this.host : '');
        return out + this.pathname + this.search + this.hash;
      }
      toString() { return this.href; }
      toJSON() { return this.href; }
    }
    globalThis.URL = DvURL;
  }

  // —— HTML 实体 ——
  const ENTITIES = {
    amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: '\u00a0',
    mdash: '\u2014', ndash: '\u2013', hellip: '\u2026', laquo: '\u00ab', raquo: '\u00bb',
    copy: '\u00a9', reg: '\u00ae', bull: '\u2022', middot: '\u00b7', times: '\u00d7',
    divide: '\u00f7', rsquo: '\u2019', lsquo: '\u2018', rdquo: '\u201d', ldquo: '\u201c',
    trade: '\u2122', yen: '\u00a5', euro: '\u20ac', pound: '\u00a3', cent: '\u00a2',
    deg: '\u00b0', plusmn: '\u00b1', sup2: '\u00b2', sup3: '\u00b3', frac12: '\u00bd',
    hearts: '\u2665', spades: '\u2660', clubs: '\u2663', diams: '\u2666', star: '\u2606',
    ensp: '\u2002', emsp: '\u2003', thinsp: '\u2009', zwj: '\u200d', zwnj: '\u200c'
  };
  function decodeEntities(text) {
    if (text.indexOf('&') < 0) return text;
    return text.replace(/&(#[xX][0-9a-fA-F]+|#\d+|[A-Za-z][A-Za-z0-9]+);/g, function (all, ent) {
      if (ent.charAt(0) === '#') {
        const code = ent.charAt(1) === 'x' || ent.charAt(1) === 'X' ? parseInt(ent.slice(2), 16) : parseInt(ent.slice(1), 10);
        if (Number.isFinite(code) && code > 0 && code <= 0x10ffff) {
          try { return String.fromCodePoint(code); } catch (_) { return all; }
        }
        return all;
      }
      const named = ENTITIES[ent];
      return named === undefined ? all : named;
    });
  }

  // —— HTML 解析（容错，不执行脚本） ——
  const VOID = new Set(['area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr']);
  const RAW = new Set(['script', 'style']);
  const BLOCK = new Set(['address', 'article', 'aside', 'blockquote', 'details', 'div', 'dl', 'fieldset', 'figcaption', 'figure', 'footer', 'form', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'header', 'hgroup', 'main', 'nav', 'ol', 'p', 'pre', 'section', 'table', 'ul']);

  function parseHTML(html) {
    const source = String(html == null ? '' : html);
    const root = { t: 'd', tag: '#document', attrs: {}, kids: [], parent: null, removed: false };
    const stack = [root];
    const len = source.length;
    let i = 0;
    const current = function () { return stack[stack.length - 1]; };
    const pushText = function (text) {
      if (!text) return;
      const parent = current();
      const last = parent.kids[parent.kids.length - 1];
      if (last && last.t === 't') last.text += text;
      else parent.kids.push({ t: 't', text: text, parent: parent });
    };
    const closeTag = function (tag) {
      for (let idx = stack.length - 1; idx > 0; idx--) {
        if (stack[idx].tag === tag) { stack.length = idx; return true; }
      }
      return false;
    };
    const autoClose = function (tag) {
      const top = current();
      if (!top || top.t !== 'e') return;
      if (tag === 'li' && top.tag === 'li') stack.pop();
      else if ((tag === 'dt' || tag === 'dd') && (top.tag === 'dt' || top.tag === 'dd')) stack.pop();
      else if (top.tag === 'p' && BLOCK.has(tag)) stack.pop();
      else if (tag === 'tr' && top.tag === 'tr') stack.pop();
      else if ((tag === 'td' || tag === 'th') && (top.tag === 'td' || top.tag === 'th')) stack.pop();
      else if (tag === 'option' && top.tag === 'option') stack.pop();
    };
    while (i < len) {
      if (source.charAt(i) !== '<') {
        const next = source.indexOf('<', i);
        const end = next < 0 ? len : next;
        pushText(decodeEntities(source.slice(i, end)));
        i = end;
        continue;
      }
      if (source.startsWith('<!--', i)) {
        const end = source.indexOf('-->', i + 4);
        i = end < 0 ? len : end + 3;
        continue;
      }
      if (source.startsWith('<![CDATA[', i)) {
        const end = source.indexOf(']]>', i + 9);
        pushText(source.slice(i + 9, end < 0 ? len : end));
        i = end < 0 ? len : end + 3;
        continue;
      }
      if (source.charAt(i + 1) === '!' || source.charAt(i + 1) === '?') {
        const end = source.indexOf('>', i + 2);
        i = end < 0 ? len : end + 1;
        continue;
      }
      if (source.charAt(i + 1) === '/') {
        const m = /^<\/\s*([A-Za-z][\w:-]*)\s*>/.exec(source.slice(i));
        if (m) { closeTag(m[1].toLowerCase()); i += m[0].length; }
        else { pushText('<'); i++; }
        continue;
      }
      if (!/[A-Za-z]/.test(source.charAt(i + 1) || '')) { pushText('<'); i++; continue; }
      let j = i + 1;
      while (j < len && /[\w:-]/.test(source.charAt(j))) j++;
      const tag = source.slice(i + 1, j).toLowerCase();
      const attrs = {};
      let selfClose = false;
      while (j < len) {
        while (j < len && /\s/.test(source.charAt(j))) j++;
        if (j >= len) break;
        if (source.charAt(j) === '>') { j++; break; }
        if (source.charAt(j) === '/' && source.charAt(j + 1) === '>') { selfClose = true; j += 2; break; }
        if (source.charAt(j) === '/') { j++; continue; }
        let aStart = j;
        while (j < len && !/[\s=/>]/.test(source.charAt(j))) j++;
        const name = source.slice(aStart, j).toLowerCase();
        while (j < len && /\s/.test(source.charAt(j))) j++;
        let value = '';
        if (source.charAt(j) === '=') {
          j++;
          while (j < len && /\s/.test(source.charAt(j))) j++;
          if (source.charAt(j) === '"' || source.charAt(j) === "'") {
            const q = source.charAt(j++);
            const vStart = j;
            const end = source.indexOf(q, j);
            if (end < 0) { value = source.slice(vStart); j = len; }
            else { value = source.slice(vStart, end); j = end + 1; }
          } else {
            const vStart = j;
            while (j < len && !/[\s>]/.test(source.charAt(j))) j++;
            value = source.slice(vStart, j);
          }
        }
        if (name) attrs[name] = decodeEntities(value);
      }
      autoClose(tag);
      const node = { t: 'e', tag: tag, attrs: attrs, kids: [], parent: current(), removed: false };
      current().kids.push(node);
      if (RAW.has(tag)) {
        const re = new RegExp('</\\s*' + tag + '\\s*>', 'i');
        const rest = source.slice(j);
        const m = re.exec(rest);
        const rawEnd = m ? j + m.index : len;
        const closeEnd = m ? j + m.index + m[0].length : len;
        if (rawEnd > j) node.kids.push({ t: 't', text: source.slice(j, rawEnd), parent: node });
        i = closeEnd;
        continue;
      }
      if (!VOID.has(tag) && !selfClose) stack.push(node);
      i = j;
    }
    return root;
  }

  // —— 选择器 ——
  function splitTop(text, sep) {
    const parts = [];
    let depthB = 0, depthP = 0, quote = '', start = 0;
    for (let i = 0; i < text.length; i++) {
      const ch = text.charAt(i);
      if (quote) { if (ch === quote && text.charAt(i - 1) !== '\\') quote = ''; continue; }
      if (ch === '"' || ch === "'") { quote = ch; continue; }
      if (ch === '[') depthB++;
      else if (ch === ']') depthB = Math.max(0, depthB - 1);
      else if (ch === '(') depthP++;
      else if (ch === ')') depthP = Math.max(0, depthP - 1);
      else if (ch === sep && depthB === 0 && depthP === 0) {
        parts.push(text.slice(start, i));
        start = i + 1;
      }
    }
    parts.push(text.slice(start));
    return parts;
  }

  function parseCompound(text) {
    const compound = { tag: '', id: '', classes: [], attrs: [], nots: [], pseudos: [] };
    let i = 0;
    const len = text.length;
    if (text.charAt(i) === '*') { i++; }
    else if (/[A-Za-z]/.test(text.charAt(i) || '')) {
      const m = /^[A-Za-z][\w-]*/.exec(text.slice(i));
      compound.tag = m[0].toLowerCase();
      i += m[0].length;
    }
    while (i < len) {
      const ch = text.charAt(i);
      if (ch === '#') {
        const m = /^#([\w-]+)/.exec(text.slice(i));
        if (!m) throw new Error('无效选择器：' + text);
        compound.id = m[1]; i += m[0].length;
      } else if (ch === '.') {
        const m = /^\.([\w-]+)/.exec(text.slice(i));
        if (!m) throw new Error('无效选择器：' + text);
        compound.classes.push(m[1]); i += m[0].length;
      } else if (ch === '[') {
        let end = i + 1, quote = '';
        while (end < len) {
          const c = text.charAt(end);
          if (quote) { if (c === quote && text.charAt(end - 1) !== '\\') quote = ''; }
          else if (c === '"' || c === "'") quote = c;
          else if (c === ']') break;
          end++;
        }
        if (end >= len) throw new Error('无效选择器：' + text);
        const content = text.slice(i + 1, end).trim();
        const m = /^([\w:-]+)\s*(?:([~|^$*!]?=)\s*(.*))?$/.exec(content);
        if (!m) throw new Error('无效属性选择器：' + content);
        let value = m[3];
        if (value !== undefined) {
          value = value.trim();
          if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'"))) value = value.slice(1, -1);
          value = value.replace(/\\(.)/g, '$1');
        }
        compound.attrs.push({ name: m[1].toLowerCase(), op: m[2] || '', value: value === undefined ? '' : value });
        i = end + 1;
      } else if (ch === ':') {
        const m = /^:([\w-]+)/.exec(text.slice(i));
        if (!m) throw new Error('无效伪类：' + text);
        const name = m[1].toLowerCase();
        i += m[0].length;
        if (text.charAt(i) === '(') {
          let depth = 1, j = i + 1, quote = '';
          while (j < len && depth > 0) {
            const c = text.charAt(j);
            if (quote) { if (c === quote && text.charAt(j - 1) !== '\\') quote = ''; }
            else if (c === '"' || c === "'") quote = c;
            else if (c === '(') depth++;
            else if (c === ')') depth--;
            j++;
          }
          const inner = text.slice(i + 1, j - 1);
          i = j;
          if (name === 'not') compound.nots.push(parseSelector(inner));
          else compound.pseudos.push({ name: name, arg: inner });
        } else {
          compound.pseudos.push({ name: name, arg: '' });
        }
      } else {
        throw new Error('无效选择器：' + text);
      }
    }
    return compound;
  }

  function parseComplex(text) {
    const parts = [];
    let current = '';
    let i = 0, depthB = 0, depthP = 0, quote = '';
    const flush = function (combinator) {
      if (current.trim()) parts.push({ combinator: combinator, compound: parseCompound(current.trim()) });
      current = '';
    };
    let pending = null;
    while (i < text.length) {
      const ch = text.charAt(i);
      if (quote) { current += ch; if (ch === quote && text.charAt(i - 1) !== '\\') quote = ''; i++; continue; }
      if (ch === '"' || ch === "'") { quote = ch; current += ch; i++; continue; }
      if (ch === '[') depthB++;
      else if (ch === ']') depthB = Math.max(0, depthB - 1);
      else if (ch === '(') depthP++;
      else if (ch === ')') depthP = Math.max(0, depthP - 1);
      if (depthB === 0 && depthP === 0 && (/\s/.test(ch) || ch === '>' || ch === '+' || ch === '~')) {
        let combinator = null;
        if (ch === '>' || ch === '+' || ch === '~') {
          // 先结算紧随组合符的空白
          while (i < text.length && /\s/.test(text.charAt(i))) i++;
          combinator = ch;
          i++;
          while (i < text.length && /\s/.test(text.charAt(i))) i++;
          flush(pending || ' ');
          pending = combinator;
          continue;
        }
        while (i < text.length && /\s/.test(text.charAt(i))) i++;
        if (current.trim()) {
          flush(pending || ' ');
          pending = ' ';
        }
        continue;
      }
      current += ch;
      i++;
    }
    flush(pending || ' ');
    return parts;
  }

  function parseSelector(text) {
    return splitTop(String(text), ',').map(function (part) { return parseComplex(part.trim()); }).filter(function (parts) { return parts.length > 0; });
  }

  function elementChildren(node) {
    if (!node || !node.kids) return [];
    return node.kids.filter(function (kid) { return kid.t === 'e'; });
  }
  function previousElement(node) {
    if (!node || !node.parent) return null;
    const siblings = elementChildren(node.parent);
    const index = siblings.indexOf(node);
    return index > 0 ? siblings[index - 1] : null;
  }
  function nextElement(node) {
    if (!node || !node.parent) return null;
    const siblings = elementChildren(node.parent);
    const index = siblings.indexOf(node);
    return index >= 0 && index + 1 < siblings.length ? siblings[index + 1] : null;
  }
  function nodeText(node) {
    if (!node) return '';
    if (node.t === 't') return node.text || '';
    if (node.t === 'd' || node.t === 'e') {
      let out = '';
      for (const kid of node.kids || []) out += nodeText(kid);
      return out;
    }
    return '';
  }
  function hasClass(node, cls) {
    const raw = node.attrs && node.attrs['class'];
    if (!raw) return false;
    return String(raw).split(/\s+/).indexOf(cls) >= 0;
  }
  function matchCompound(node, compound) {
    if (!node || node.t !== 'e') return false;
    if (compound.tag && node.tag !== compound.tag) return false;
    if (compound.id && (node.attrs.id || '') !== compound.id) return false;
    for (const cls of compound.classes) if (!hasClass(node, cls)) return false;
    for (const attr of compound.attrs) {
      const name = attr.name;
      if (!(name in node.attrs)) return false;
      if (!attr.op) continue;
      const actual = String(node.attrs[name]);
      const expected = attr.value;
      if (attr.op === '=' && actual !== expected) return false;
      if (attr.op === '!=' && actual === expected) return false;
      if (attr.op === '^=' && !actual.startsWith(expected)) return false;
      if (attr.op === '$=' && !actual.endsWith(expected)) return false;
      if (attr.op === '*=' && actual.indexOf(expected) < 0) return false;
      if (attr.op === '~=' && actual.split(/\s+/).indexOf(expected) < 0) return false;
      if (attr.op === '|=' && actual !== expected && !actual.startsWith(expected + '-')) return false;
    }
    for (const not of compound.nots) if (matchSelectorAny(node, not)) return false;
    for (const pseudo of compound.pseudos) {
      if (pseudo.name === 'first' || pseudo.name === 'first-child') {
        if (previousElement(node)) return false;
      } else if (pseudo.name === 'last' || pseudo.name === 'last-child') {
        if (nextElement(node)) return false;
      } else if (pseudo.name === 'empty') {
        if ((node.kids || []).some(function (kid) { return kid.t === 'e' || (kid.t === 't' && String(kid.text).trim()); })) return false;
      } else if (pseudo.name === 'contains') {
        if (nodeText(node).indexOf(pseudo.arg) < 0) return false;
      } else if (pseudo.name === 'nth-child') {
        const siblings = elementChildren(node.parent);
        const index = siblings.indexOf(node) + 1;
        const arg = pseudo.arg.trim();
        if (arg === 'odd' && index % 2 !== 1) return false;
        else if (arg === 'even' && index % 2 !== 0) return false;
        else if (/^\d+$/.test(arg) && index !== Number(arg)) return false;
      } else {
        return false;
      }
    }
    return true;
  }
  function matchComplexAt(node, parts, index, scopeRoot) {
    const part = parts[index];
    if (!matchCompound(node, part.compound)) return false;
    if (index === 0) return true;
    const combinator = part.combinator;
    if (combinator === '>') {
      return node.parent && node.parent.t === 'e' && matchComplexAt(node.parent, parts, index - 1, scopeRoot);
    }
    if (combinator === '+') {
      const prev = previousElement(node);
      return !!prev && matchComplexAt(prev, parts, index - 1, scopeRoot);
    }
    if (combinator === '~') {
      let prev = previousElement(node);
      while (prev) { if (matchComplexAt(prev, parts, index - 1, scopeRoot)) return true; prev = previousElement(prev); }
      return false;
    }
    let parent = node.parent;
    while (parent && parent.t === 'e') {
      if (matchComplexAt(parent, parts, index - 1, scopeRoot)) return true;
      parent = parent.parent;
    }
    return false;
  }
  function matchSelectorAny(node, groups) {
    for (const parts of groups) {
      if (parts.length && matchComplexAt(node, parts, parts.length - 1, null)) return true;
    }
    return false;
  }
  function queryAll(root, selector) {
    const groups = parseSelector(selector);
    const result = [];
    const seen = new Set();
    const walk = function (node) {
      if (node.t === 'e' && !node.removed && matchSelectorAny(node, groups) && !seen.has(node)) {
        seen.add(node); result.push(node);
      }
      for (const kid of node.kids || []) {
        if (kid.t === 'e' && !kid.removed) walk(kid);
      }
    };
    walk(root);
    return result;
  }
  function queryDescendants(root, selector) {
    const groups = parseSelector(selector);
    const result = [];
    const seen = new Set();
    const walk = function (node) {
      for (const kid of node.kids || []) {
        if (kid.t !== 'e' || kid.removed) continue;
        if (matchSelectorAny(kid, groups) && !seen.has(kid)) { seen.add(kid); result.push(kid); }
        walk(kid);
      }
    };
    walk(root);
    return result;
  }
  function escapeHtml(text) {
    return String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }
  function serializeNode(node, parentTag) {
    if (!node) return '';
    if (node.t === 't') {
      if (parentTag === 'script' || parentTag === 'style') return node.text || '';
      return escapeHtml(node.text || '');
    }
    if (node.t === 'e') {
      let out = '<' + node.tag;
      for (const key of Object.keys(node.attrs || {})) {
        out += ' ' + key + '="' + String(node.attrs[key]).replace(/&/g, '&amp;').replace(/"/g, '&quot;') + '"';
      }
      out += '>';
      for (const kid of node.kids || []) out += serializeNode(kid, node.tag);
      return out + '</' + node.tag + '>';
    }
    return '';
  }
  function cloneNode(node, parent) {
    if (node.t === 't') return { t: 't', text: node.text, parent: parent };
    const copy = { t: node.t, tag: node.tag, attrs: Object.assign({}, node.attrs || {}), kids: [], parent: parent, removed: false };
    for (const kid of node.kids || []) copy.kids.push(cloneNode(kid, copy));
    return copy;
  }
  function detach(node) {
    if (!node || !node.parent) return;
    const parent = node.parent;
    const idx = parent.kids.indexOf(node);
    if (idx >= 0) parent.kids.splice(idx, 1);
    node.parent = null;
    node.removed = true;
  }

  function selection(arr) {
    const nodes = arr.slice();
    const sel = {
      length: nodes.length,
      each: function (fn) {
        for (let i = 0; i < nodes.length; i++) {
          if (fn.call(nodes[i], i, nodes[i]) === false) break;
        }
        return sel;
      },
      filter: function (arg) {
        const out = [];
        if (typeof arg === 'function') {
          for (let i = 0; i < nodes.length; i++) if (arg.call(nodes[i], i, nodes[i])) out.push(nodes[i]);
        } else if (typeof arg === 'string') {
          const groups = parseSelector(arg);
          for (const node of nodes) if (matchSelectorAny(node, groups)) out.push(node);
        }
        return selection(out);
      },
      find: function (selector) {
        const out = [];
        const seen = new Set();
        for (const node of nodes) {
          if (node.t === 'd' || node.t === 'e') {
            for (const hit of queryDescendants(node, selector)) {
              if (!seen.has(hit)) { seen.add(hit); out.push(hit); }
            }
          }
        }
        return selection(out);
      },
      first: function () { return selection(nodes.length ? [nodes[0]] : []); },
      last: function () { return selection(nodes.length ? [nodes[nodes.length - 1]] : []); },
      eq: function (index) {
        const i = Number(index);
        const position = i < 0 ? nodes.length + i : i;
        return selection(position >= 0 && position < nodes.length ? [nodes[position]] : []);
      },
      toArray: function () { return nodes.slice(); },
      get: function (index) { return Number(index) < 0 ? nodes[nodes.length + Number(index)] : nodes[Number(index)]; },
      clone: function () {
        const out = nodes.map(function (node) { return cloneNode(node, null); });
        return selection(out);
      },
      remove: function () {
        for (const node of nodes) detach(node);
        return sel;
      },
      attr: function (name, value) {
        if (name === undefined) return undefined;
        const key = String(name).toLowerCase();
        if (value === undefined) {
          const node = nodes[0];
          if (!node || node.t !== 'e' || !node.attrs) return undefined;
          return Object.prototype.hasOwnProperty.call(node.attrs, key) ? node.attrs[key] : undefined;
        }
        for (const node of nodes) if (node.t === 'e' && node.attrs) node.attrs[key] = String(value);
        return sel;
      },
      removeAttr: function (name) {
        const key = String(name).toLowerCase();
        for (const node of nodes) if (node.t === 'e' && node.attrs) delete node.attrs[key];
        return sel;
      },
      text: function () {
        let out = '';
        for (const node of nodes) out += nodeText(node);
        return out;
      },
      html: function () {
        const node = nodes[0];
        if (!node) return undefined;
        if (node.t === 't') return node.text || '';
        if (node.t === 'e' || node.t === 'd') {
          let out = '';
          for (const kid of node.kids || []) out += serializeNode(kid, node.t === 'e' ? node.tag : '');
          return out;
        }
        return '';
      },
      next: function () {
        const out = [];
        for (const node of nodes) {
          const sibling = nextElement(node);
          if (sibling && out.indexOf(sibling) < 0) out.push(sibling);
        }
        return selection(out);
      },
      prev: function () {
        const out = [];
        for (const node of nodes) {
          const sibling = previousElement(node);
          if (sibling && out.indexOf(sibling) < 0) out.push(sibling);
        }
        return selection(out);
      },
      closest: function (selector) {
        const groups = parseSelector(selector);
        const out = [];
        for (const node of nodes) {
          let current = node;
          while (current && current.t === 'e') {
            if (matchSelectorAny(current, groups)) { if (out.indexOf(current) < 0) out.push(current); break; }
            current = current.parent;
          }
        }
        return selection(out);
      },
      children: function (selector) {
        const out = [];
        const groups = selector ? parseSelector(selector) : null;
        for (const node of nodes) {
          for (const kid of elementChildren(node)) {
            if (!groups || matchSelectorAny(kid, groups)) { if (out.indexOf(kid) < 0) out.push(kid); }
          }
        }
        return selection(out);
      },
      parent: function () {
        const out = [];
        for (const node of nodes) if (node.parent && node.parent.t === 'e' && out.indexOf(node.parent) < 0) out.push(node.parent);
        return selection(out);
      },
      is: function (selector) {
        const groups = parseSelector(selector);
        for (const node of nodes) if (matchSelectorAny(node, groups)) return true;
        return false;
      },
      hasClass: function (cls) { return nodes.some(function (node) { return hasClass(node, cls); }); },
      addClass: function (cls) {
        for (const node of nodes) {
          if (node.t !== 'e' || !node.attrs) continue;
          if (!node.attrs['class']) node.attrs['class'] = cls;
          else if (!hasClass(node, cls)) node.attrs['class'] += ' ' + cls;
        }
        return sel;
      },
      removeClass: function (cls) {
        for (const node of nodes) {
          if (node.t !== 'e' || !node.attrs || !node.attrs['class']) continue;
          node.attrs['class'] = node.attrs['class'].split(/\s+/).filter(function (c) { return c && c !== cls; }).join(' ');
        }
        return sel;
      },
      map: function (fn) {
        const out = [];
        for (let i = 0; i < nodes.length; i++) {
          const value = fn.call(nodes[i], i, nodes[i]);
          if (value !== null && value !== undefined) out.push(value);
        }
        return out;
      }
    };
    for (let i = 0; i < nodes.length; i++) sel[i] = nodes[i];
    return sel;
  }

  function loadHtml(html) {
    const root = parseHTML(html);
    const $ = function (input) {
      if (input === undefined || input === null) return selection([]);
      if (typeof input === 'string') return selection(queryAll(root, input));
      if (input && typeof input === 'object') {
        if (typeof input.length === 'number' && input.t === undefined && typeof input.each !== 'function') {
          const arr = [];
          for (let i = 0; i < input.length; i++) if (input[i] && input[i].t) arr.push(input[i]);
          return selection(arr);
        }
        if (input.t) return selection([input]);
        if (typeof input.each === 'function' && typeof input.toArray === 'function') return selection(input.toArray());
      }
      return selection([]);
    };
    $.root = root;
    $.query = function (selector) { return selection(queryAll(root, selector)); };
    return $;
  }

  globalThis.__dvHtml = { load: loadHtml, parse: parseHTML, parseSelector: parseSelector };
})();
