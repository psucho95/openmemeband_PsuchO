// Общее для двух экранов: они делят одно приложение, но каждый собран со своей копией этого файла,
// поэтому состояние лежит в globalThis.
//
// Экранов два из-за свайпа «назад»: на Redmi Watch 6 его нельзя перехватить (onBackPress не приходит),
// и с единственного экрана он закрывает приложение. С маршрута он возвращает на главный экран.
import interconnect from '@system.interconnect'
import brightness from '@system.brightness'
import vibrator from '@system.vibrator'
import storage from '@system.storage'
import file from '@system.file'
import { createLink } from '../../../shared/link.js'

const KEY = '__omb_nav__'
const host = typeof globalThis !== 'undefined' ? globalThis : global
if (!host[KEY]) {
  host[KEY] = {
    set: { keep: true, back: true }, // настройки: не гасить экран, возвращаться к маршруту
    loaded: false,
    trip: null, // последний шаг, пока маршрут идёт
    demo: false,
    pics: {}, // контуры манёвров по ключу: телефон шлёт каждый один раз
    files: {}, // гладкие картинки, уже записанные в память часов: "ключ_стиль" -> адрес
    asked: {},
    imageOk: false, // хоть одна картинка показалась: контур под ней больше не нужен
    imageBad: false, // часы не показывают картинки из памяти: остаются контуры
    inRoute: false, // экран маршрута открыт поверх главного
    off: null, // сдвиг времени и 12/24 часа с телефона
    h24: true,
    aliveAt: 0
  }
}
export const G = host[KEY]

export function loadSettings(done) {
  if (G.loaded) { done(); return }
  G.loaded = true
  try {
    storage.get({
      key: 'settings',
      success: (v) => {
        try { const s = JSON.parse(v); G.set.keep = s.keep !== false; G.set.back = s.back !== false } catch (e) {}
        done()
      },
      fail: done
    })
  } catch (e) { done() }
}

export function saveSettings() {
  try { storage.set({ key: 'settings', value: JSON.stringify(G.set), success: () => {}, fail: () => {} }) } catch (e) {}
}

// Просьба не гасить экран повторяется, пока идёт маршрут: одного раза системе может не хватить
export function keepOn(on) {
  try { brightness.setKeepScreenOn({ keepScreenOn: on && G.set.keep, success: () => {}, fail: () => {} }) } catch (e) {}
}

const VIB = {
  l: [['short', 0], ['short', 260], ['long', 520]],
  r: [['long', 0], ['short', 1150], ['short', 1410]],
  u: [['long', 0], ['short', 1150], ['long', 1410]],
  s: [['long', 0]],
  a: [['long', 0], ['long', 1200], ['long', 2400]]
}
let vibs = []
export function quiet() { vibs.forEach((t) => clearTimeout(t)); vibs = [] }
export function buzz(code) {
  const seq = VIB[code]
  if (!seq) return
  quiet()
  seq.forEach((s) => {
    const f = () => { try { vibrator.vibrate({ mode: s[0] }) } catch (x) {} }
    if (s[1]) vibs.push(setTimeout(f, s[1])); else f()
  })
}

export function clockText() {
  const d = new Date()
  let h = d.getHours()
  let m = d.getMinutes()
  if (G.off !== null) {
    const l = new Date(d.getTime() + G.off * 60000)
    h = l.getUTCHours()
    m = l.getUTCMinutes()
  }
  if (!G.h24) h = h % 12 === 0 ? 12 : h % 12
  return h + ':' + (m < 10 ? '0' + m : m)
}

function remember(m) {
  if (Object.keys(G.pics).length > 8) G.pics = {}
  if (m.k && (m.r || m.g)) G.pics[m.k] = { r: m.r, g: m.g }
  if (m.nk && (m.nr || m.ng)) G.pics['n' + m.nk] = { r: m.nr, g: m.ng }
}

const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/'
function bytes(s) {
  const out = new Uint8Array(Math.floor(s.length * 3 / 4) - (s.endsWith('==') ? 2 : s.endsWith('=') ? 1 : 0))
  let n = 0
  let bits = 0
  let acc = 0
  for (let i = 0; i < s.length && n < out.length; i++) {
    const v = B64.indexOf(s.charAt(i))
    if (v < 0) continue
    acc = ((acc << 6) | v) & 0xffffff
    bits += 6
    if (bits >= 8) { bits -= 8; out[n++] = (acc >> bits) & 255 }
  }
  return out
}

// Гладкую картинку манёвра телефон присылает по просьбе; показать её можно только файлом
export function savePicture(m, done) {
  if (!m.k || !m.s || !m.b) return
  const id = m.k + '_' + m.s
  const uri = 'internal://files/nav_' + id + '.png'
  try {
    file.writeArrayBuffer({
      uri,
      buffer: bytes(m.b).buffer,
      success: () => { G.files[id] = uri; done() },
      fail: () => { G.imageBad = true }
    })
  } catch (e) { G.imageBad = true }
}

export function askPicture(link, k, s) {
  const id = k + '_' + s
  if (!link || !k || G.imageBad || G.files[id]) return
  const a = G.asked[id] || { n: 0, at: 0 }
  if (a.n >= 3 || Date.now() - a.at < 6000) return
  G.asked[id] = { n: a.n + 1, at: Date.now() }
  link.send({ t: 'pic', k, s })
}

// 0 далеко, 1 скоро, 2 сейчас: телефон считает по скорости, старая версия этого не шлёт
export function level(m) { return typeof m.c === 'number' ? m.c : isClose(m.d) ? 1 : 0 }

// "168 м", "Поверните налево" -> Через | 168 | метров. Когда идти прямо, до поворота ещё далеко: «Ещё»
export function phrase(d, i, lvl) {
  const p = /^\s*([\d.,\s]*\d)\s*(\S*)/.exec(d || '')
  if (!p) return { pre: '', num: d || '', unit: '' }
  const num = p[1]
  const u = p[2].toLowerCase()
  const onward = /прямо|почти|straight|almost/i.test(i || '')
  const russian = /[а-яё]/i.test(p[2] + (i || ''))
  if (lvl === 2 && !onward) return { pre: '', num: russian ? 'Сейчас' : 'Now', unit: '' }
  if (!russian) return { pre: onward ? '' : 'In', num, unit: p[2] }
  let unit = p[2]
  if (u === 'м' || u === 'm') {
    const n = parseInt(num.replace(/\s/g, ''), 10)
    const a = n % 10
    const b = n % 100
    unit = /[.,]/.test(num) || (a > 1 && a < 5 && (b < 12 || b > 14)) ? 'метра' : a === 1 && b !== 11 ? 'метр' : 'метров'
  } else if (u === 'km') unit = 'км'
  return { pre: onward ? 'Ещё' : 'Через', num, unit }
}

// Связь держит тот экран, который виден: появившись, он забирает её и просит текущий шаг (hello)
export function openLink(page) {
  return createLink(interconnect, {
    onOpen: () => page.online(true),
    onClose: () => page.online(false),
    onMessage: (m) => {
      if (m.t === 'clock') {
        if (typeof m.o === 'number') G.off = m.o
        G.h24 = m.h24 !== false
        page.tick()
      } else {
        if (m.t === 'nav') { G.trip = m; remember(m) }
        else if (m.t === 'idle' || m.t === 'end') G.trip = null
        page.onMsg(m)
      }
    }
  })
}

// По этим сообщениям телефон знает, что приложение открыто; замолчало - откроет его к манёвру
export function alive(link) {
  if (!link || Date.now() - G.aliveAt < 8000) return
  G.aliveAt = Date.now()
  link.send({ t: 'alive' })
}

// До поворота 50 м и меньше (150 ft)
function isClose(d) {
  const p = /^\s*([\d.,]+)\s*(\S*)/.exec(d || '')
  if (!p) return false
  const n = parseFloat(p[1].replace(',', '.'))
  const u = p[2].toLowerCase()
  return u === 'm' || u === 'м' || u === 'yd' ? n <= 50 : u === 'ft' || u === 'фт' ? n <= 150 : false
}
