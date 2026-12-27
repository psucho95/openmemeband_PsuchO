// Общее для двух экранов: они делят одно приложение, но каждый собран со своей копией этого файла,
// поэтому состояние лежит в globalThis.
//
// Экранов два из-за свайпа «назад»: на Redmi Watch 6 его нельзя перехватить (onBackPress не приходит),
// и с единственного экрана он закрывает приложение. С маршрута он возвращает на главный экран.
import interconnect from '@system.interconnect'
import brightness from '@system.brightness'
import vibrator from '@system.vibrator'
import storage from '@system.storage'
import { createLink } from '../../../shared/link.js'

const KEY = '__omb_nav__'
const host = typeof globalThis !== 'undefined' ? globalThis : global
if (!host[KEY]) {
  host[KEY] = {
    set: { keep: true, back: true }, // настройки: не гасить экран, возвращаться к маршруту
    loaded: false,
    trip: null, // последний шаг, пока маршрут идёт
    demo: false,
    pics: {}, // картинки манёвров по ключу: телефон шлёт каждую один раз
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
  if (m.k && m.g) G.pics[m.k] = m.g
  if (m.nk && m.ng) G.pics[m.nk] = m.ng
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
export function isClose(d) {
  const p = /^\s*([\d.,]+)\s*(\S*)/.exec(d || '')
  if (!p) return false
  const n = parseFloat(p[1].replace(',', '.'))
  const u = p[2].toLowerCase()
  return u === 'm' || u === 'м' || u === 'yd' ? n <= 50 : u === 'ft' || u === 'фт' ? n <= 150 : false
}
