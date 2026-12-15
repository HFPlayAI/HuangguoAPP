'use strict';

const controllers = new Map();
const encoder = new TextEncoder();
const paddingBlock = new Uint8Array(16).fill(16);
let keyTextCache = '';
let keyPromiseCache = null;

function imageMime(bytes) {
  if (!bytes || bytes.length < 4) return '';
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) return 'image/jpeg';
  if (bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) return 'image/png';
  if (bytes[0] === 0x47 && bytes[1] === 0x49 && bytes[2] === 0x46) return 'image/gif';
  if (bytes.length > 11 && bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46
      && bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50) {
    return 'image/webp';
  }
  return '';
}

function subtleKey(keyText) {
  if (keyTextCache !== keyText || !keyPromiseCache) {
    keyTextCache = keyText;
    keyPromiseCache = crypto.subtle.importKey(
      'raw', encoder.encode(keyText), { name: 'AES-CBC' }, false, ['encrypt', 'decrypt']);
  }
  return keyPromiseCache;
}

async function decryptNoPadding(cipher, keyText, ivText) {
  const key = await subtleKey(keyText);
  const length = cipher.length;
  const aligned = (length + 15) & ~15;
  const full = new Uint8Array(aligned + 16);
  full.set(cipher);
  const lastBlock = full.subarray(aligned - 16, aligned);
  const padBlock = new Uint8Array(await crypto.subtle.encrypt(
    { name: 'AES-CBC', iv: lastBlock }, key, paddingBlock));
  full.set(padBlock.subarray(0, 16), aligned);
  const plain = new Uint8Array(await crypto.subtle.decrypt(
    { name: 'AES-CBC', iv: encoder.encode(ivText) }, key, full));
  return plain.length === length ? plain : plain.subarray(0, length);
}

async function fetchImage(url, keyText, ivText, timeout, controller) {
  const timer = setTimeout(() => controller.abort(), timeout);
  try {
    const response = await fetch(url, {
      method: 'GET',
      mode: 'cors',
      cache: 'default',
      signal: controller.signal
    });
    if (!response.ok) throw new Error('HTTP ' + response.status);
    const cipher = new Uint8Array(await response.arrayBuffer());
    if (!cipher.length) throw new Error('封面数据为空');
    let plain = cipher;
    if (!imageMime(plain)) plain = await decryptNoPadding(plain, keyText, ivText);
    const mime = imageMime(plain);
    if (!mime) throw new Error('封面解密结果无效');
    return { bytes: plain, mime };
  } finally {
    clearTimeout(timer);
  }
}

self.onmessage = async event => {
  const message = event.data || {};
  if (message.type === 'cancel') {
    const running = controllers.get(message.id);
    if (running) running.abort();
    return;
  }
  if (message.type !== 'fetch') return;

  const id = message.id;
  const controller = new AbortController();
  controllers.set(id, controller);
  try {
    const timeout = Math.max(500, Number(message.timeout) || 6000);
    const result = await fetchImage(
      message.url, String(message.key || ''), String(message.iv || ''), timeout, controller);
    self.postMessage(
      { id, ok: true, bytes: result.bytes.buffer, mime: result.mime },
      [result.bytes.buffer]);
  } catch (error) {
    const name = error && error.name ? error.name : '';
    const raw = error && error.message ? error.message : String(error || '封面加载失败');
    self.postMessage({
      id,
      ok: false,
      error: name === 'AbortError' ? '封面请求超时' : raw
    });
  } finally {
    controllers.delete(id);
  }
};
