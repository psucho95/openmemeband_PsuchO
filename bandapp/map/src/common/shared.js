// Общее для двух экранов карты: каждый собран со своей копией файла, поэтому состояние в globalThis
import interconnect from '@system.interconnect'
import brightness from '@system.brightness'
import { createLink } from '../../../shared/link.js'

const KEY = '__omb_map__'
const host = typeof globalThis !== 'undefined' ? globalThis : global
if (!host[KEY]) {
  host[KEY] = {
    on: false, // телефон держит карту открытой
    pan: false, // сдвиги пальцем тоже слать
    top: false // поверх главного открыт экран карты
  }
}
export const G = host[KEY]

export function keepOn(on) {
  try { brightness.setKeepScreenOn({ keepScreenOn: on, success: () => {}, fail: () => {} }) } catch (e) {}
}

// Связь держит тот экран, который виден; в ответ на hello телефон говорит, открыта ли карта
export function openLink(page) {
  return createLink(interconnect, {
    onOpen: () => page.online(true),
    onClose: () => page.online(false),
    onMessage: (m) => {
      if (m.t === 'map') { G.on = !!m.on; G.pan = !!m.p }
      page.onMsg(m)
    }
  })
}

const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
const CODE = new Uint8Array(128)
for (let i = 0; i < 64; i++) CODE[B64.charCodeAt(i)] = i
export function decode(s) {
  const end = s.charAt(s.length - 2) === '=' ? 2 : s.charAt(s.length - 1) === '=' ? 1 : 0
  const out = new Uint8Array(Math.floor(s.length / 4) * 3 - end)
  let n = 0
  for (let i = 0; i + 3 < s.length; i += 4) {
    const v = (CODE[s.charCodeAt(i)] << 18) | (CODE[s.charCodeAt(i + 1)] << 12) | (CODE[s.charCodeAt(i + 2)] << 6) | CODE[s.charCodeAt(i + 3)]
    out[n++] = v >> 16
    if (n < out.length) out[n++] = (v >> 8) & 255
    if (n < out.length) out[n++] = v & 255
  }
  return out
}
