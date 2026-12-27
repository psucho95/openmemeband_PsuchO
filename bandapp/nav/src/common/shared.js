// Общее для всех экранов: они делят одно приложение, но каждый собран со своей копией этого файла,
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
    // настройки: не гасить экран, возвращаться к маршруту, «Сейчас» у поворота, раньше предупреждать на скорости
    set: { keep: true, back: true, now: true, early: true, pan: false, lang: 'ru' },
    loaded: false,
    trip: null, // последний шаг, пока маршрут идёт
    demo: false,
    pics: {}, // контуры манёвров по ключу: телефон шлёт каждый один раз
    files: {}, // гладкие картинки, уже записанные в память часов: "ключ_стиль" -> адрес
    asked: {},
    imageOk: false, // хоть одна картинка показалась: контур под ней больше не нужен
    imageBad: false, // часы не показывают картинки из памяти: остаются контуры
    inRoute: false, // поверх главного открыт экран маршрута
    inSettings: false, // или настройки
    inMap: false, // или карта с телефона
    map: false, // телефон держит карту открытой
    mapLeft: false, // с карты ушли свайпом: сразу её не открывать
    view: 'map', // что смотрели последним, карту или стрелки: туда и возвращаться
    toRoute: false, // карта закрылась сама: показать стрелки
    off: null, // сдвиг времени и 12/24 часа с телефона
    h24: true,
    aliveAt: 0
  }
}
export const G = host[KEY]

const TEXT = {
  ru: {
    wait: 'Жду телефон', waitMore: 'Маршрут из навигатора появится здесь сам',
    off: 'Телефон отключился', offMore: 'Жду, пока связь вернётся',
    idle: 'Готово к маршруту', idleMore: 'Запустите его в навигаторе на телефоне: экран откроется сам',
    trip: 'Маршрут идёт', map: 'Карта Яндекса', mapWait: 'Открываю карту на телефоне', mapGet: 'Получаю снимок', mapBad: 'Снимок не показался', toRoute: 'К маршруту', demo: 'Показать демо', settings: 'Настройки', done: 'Готово',
    then: 'затем', end: 'Маршрут завершён', now: 'Сейчас',
    setKeep: 'Не гасить экран в пути', setBack: 'Возвращаться к маршруту', setNow: '«Сейчас» у поворота',
    setEarly: 'Раннее предупреждение', setPan: 'Двигать карту пальцем', setLang: 'Язык', langName: 'Русский',
    demoTag: 'Демо', left: 'ещё ',
    right: 'Поверните направо', leftTurn: 'Поверните налево на Садовую улицу', uturn: 'Развернитесь', finish: 'Почти на месте'
  },
  en: {
    wait: 'Waiting for the phone', waitMore: 'Directions will show here by themselves',
    off: 'Phone disconnected', offMore: 'Waiting for it to come back',
    idle: 'Ready to go', idleMore: 'Start directions on the phone: this screen opens by itself',
    trip: 'On the way', map: 'Yandex map', mapWait: 'Opening the map on the phone', mapGet: 'Getting the picture', mapBad: 'Can’t show the picture', toRoute: 'Directions', demo: 'Show a demo', settings: 'Settings', done: 'Done',
    then: 'then', end: 'You have arrived', now: 'Now',
    setKeep: 'Keep the screen on', setBack: 'Return to directions', setNow: '"Now" at the turn',
    setEarly: 'Warn earlier at speed', setPan: 'Drag the map', setLang: 'Language', langName: 'English',
    demoTag: 'Demo', left: 'left ',
    right: 'Turn right', leftTurn: 'Turn left onto Garden Street', uturn: 'Make a U-turn', finish: 'Almost there'
  }
}
export function t(k) { return TEXT[G.set.lang][k] }

// Телефону нужны две настройки: от early зависит вибрация, на lang он говорит в своём демо
export function forPhone() { return { early: G.set.early ? 1 : 0, lang: G.set.lang } }

export function loadSettings(done) {
  if (G.loaded) { done(); return }
  G.loaded = true
  try {
    storage.get({
      key: 'settings',
      success: (v) => {
        try { const s = JSON.parse(v); ['keep', 'back', 'now', 'early'].forEach((k) => { G.set[k] = s[k] !== false }); G.set.pan = s.pan === true; G.set.lang = s.lang === 'en' ? 'en' : 'ru' } catch (e) {}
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

// Гладкую картинку манёвра телефон присылает по просьбе; показать её можно только файлом
export function savePicture(m, done) {
  if (!m.k || !m.s || !m.b) return
  const id = m.k + '_' + m.s
  const uri = 'internal://files/nav_' + id + '.png'
  try {
    file.writeArrayBuffer({
      uri,
      buffer: decode(m.b), // именно Uint8Array: ArrayBuffer часы не принимают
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

// Единицы навигатора на языке настроек. Регулярные выражения с кириллицей и флагом i движок часов
// понимает не так, поэтому здесь только сравнение строк
const UNITS = { 'м': 'm', 'm': 'm', 'км': 'km', 'km': 'km', 'фт': 'ft', 'фут': 'ft', 'футов': 'ft', 'ft': 'ft', 'mi': 'mi', 'миль': 'mi', 'мили': 'mi', 'yd': 'yd' }
const RU = { km: 'км', ft: 'футов', mi: 'мили', yd: 'ярдов' }

function metres(num) {
  if (num.indexOf(',') >= 0 || num.indexOf('.') >= 0) return 'метра'
  const n = parseInt(num.split(' ').join(''), 10)
  const a = n % 10
  const b = n % 100
  if (b > 10 && b < 15) return 'метров'
  return a === 1 ? 'метр' : a > 1 && a < 5 ? 'метра' : 'метров'
}

const has = (s, parts) => parts.some((x) => s.indexOf(x) >= 0)

// "168 м", "Поверните налево" -> Через | 168 | метров. Когда идти прямо, до поворота ещё далеко: «Ещё»
export function phrase(d, i, lvl) {
  const p = /^\s*([\d.,\s]*\d)\s*(\S*)/.exec(d || '')
  if (!p) return { pre: '', num: d || '', unit: '' }
  const ru = G.set.lang === 'ru'
  const text = i || ''
  const near = has(text, ['очти', 'lmost'])
  const onward = near || has(text, ['рямо', 'traight'])
  if (lvl === 2 && G.set.now && !onward) return { pre: '', num: t('now'), unit: '' }
  const u = UNITS[p[2].split('.').join('')]
  const unit = !u ? p[2] : !ru ? u : u === 'm' ? metres(p[1]) : RU[u]
  return { pre: ru ? (onward ? 'Ещё' : 'Через') : near ? '' : onward ? 'For' : 'In', num: p[1], unit }
}

// "550 м", "12:02", "8 мин" на языке настроек
export function arrival(parts) {
  const pairs = [['мин', 'min'], ['км', 'km'], ['ч', 'h'], ['м', 'm']]
  const ru = G.set.lang === 'ru'
  return (parts || []).map((x) => String(x).split('\u00a0').join(' ').split(' ').filter((w) => w !== 'ETA').map((w) => {
    const q = pairs.filter((y) => w === y[0] || w === y[1])[0]
    return q ? q[ru ? 0 : 1] : w
  }).join(' ')).join(' · ')
}

// Поверх главного экрана открыт другой
export function covered() { return G.inRoute || G.inSettings || G.inMap }

// Связь держит тот экран, который виден: появившись, он забирает её и просит текущий шаг (hello)
export function openLink(page) {
  return createLink(interconnect, {
    hello: forPhone(),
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
        else if (m.t === 'map') {
          if (m.on && !G.map) { G.mapLeft = false; G.view = 'map' }
          G.map = !!m.on
        }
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
