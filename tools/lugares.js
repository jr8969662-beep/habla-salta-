// Genera lugares-offline.js: todos los lugares de la ciudad (hospitales, cajeros, farmacias, etc.)
// para que la app los tenga desde que se instala, aunque nunca haya descargado nada.
// Lo corre GitHub una vez por semana y en cada cambio. Uso: node tools/lugares.js
const fs = require('fs');
const path = require('path');
const raiz = path.join(__dirname, '..');
const src = fs.readFileSync(path.join(raiz, 'script.js'), 'utf8');

function bloque(inicio, fin) {
    const a = src.indexOf(inicio);
    const b = src.indexOf(fin, a);
    if (a < 0 || b < 0) throw new Error('No se encontró ' + inicio);
    return src.slice(a, b + fin.length);
}
const INTENTS = eval('(' + bloque('const INTENTS = [', '\n];').replace('const INTENTS = ', '').replace(/;$/, '') + ')');
const CATEGORY_TAGS = eval('(' + bloque('const CATEGORY_TAGS = {', '\n};').replace('const CATEGORY_TAGS = ', '').replace(/;$/, '') + ')');
const tagsFor = eval('(' + bloque('function tagsFor(categoria) {', '\n}') + ')');

const BBOX = [-24.90, -65.52, -24.70, -65.30];
const KEEP = ['name', 'brand', 'operator', 'amenity', 'healthcare', 'shop', 'tourism', 'vending',
    'atm', 'emergency', 'addr:street', 'addr:housenumber', 'phone', 'contact:phone',
    'opening_hours', 'aerialway', 'aeroway', 'railway', 'historic', 'leisure', 'wikipedia', 'wikidata',
    'office', 'diplomatic', 'craft', 'highway', 'public_transport', 'diet:vegetarian', 'diet:vegan', 'diet:gluten_free'];
const SERVIDORES = [
    'https://overpass-api.de/api/interpreter',
    'https://overpass.private.coffee/api/interpreter',
    'https://maps.mail.ru/osm/tools/overpass/api/interpreter'
];

async function consultar(q) {
    for (let vuelta = 0; vuelta < 2; vuelta++) {
        for (const url of SERVIDORES) {
            try {
                const ctrl = new AbortController();
                const t = setTimeout(() => ctrl.abort(), 90000);
                const res = await fetch(url, {
                    method: 'POST', signal: ctrl.signal,
                    headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'User-Agent': 'HablaSalta/1.0' },
                    body: 'data=' + encodeURIComponent(q)
                });
                clearTimeout(t);
                if (res.ok) {
                    const j = await res.json();
                    if (Array.isArray(j.elements)) return j.elements;
                }
                console.warn(url, res.status);
            } catch (e) { console.warn(url, e.message); }
        }
        await new Promise(r => setTimeout(r, 20000));
    }
    throw new Error('Ningún servidor respondió');
}

(async () => {
    const porClave = {};
    INTENTS.forEach(it => {
        if (!it.categoria) return;
        tagsFor(it.categoria).forEach(([k, v]) => {
            porClave[k] = porClave[k] || new Set();
            v.split('|').forEach(x => porClave[k].add(x));
        });
    });
    const [s, w, n, e] = BBOX;
    const linea = k => `nwr["${k}"~"^(${[...porClave[k]].join('|')})$"](${s},${w},${n},${e});`;
    const claves = Object.keys(porClave);
    const grupos = [claves.filter(k => k === 'amenity'), claves.filter(k => k !== 'amenity')].filter(g => g.length);
    const byId = new Map();
    for (const g of grupos) {
        const els = await consultar(`[out:json][timeout:80];(\n${g.map(linea).join('\n')}\n);out center tags;`);
        els.forEach(el => byId.set(`${el.type}/${el.id}`, el));
    }
    const compact = [...byId.values()].map(el => {
        const lat = el.lat ?? (el.center && el.center.lat);
        const lon = el.lon ?? (el.center && el.center.lon);
        if (lat == null) return null;
        const tags = {};
        KEEP.forEach(k => { if (el.tags && el.tags[k]) tags[k] = el.tags[k]; });
        return { lat: +lat.toFixed(6), lon: +lon.toFixed(6), tags };
    }).filter(Boolean);
    if (compact.length < 300) throw new Error('Muy pocos lugares (' + compact.length + '), no se guarda');
    // Archivo con datos JSON puros (la app lo lee con fetch; se llama .js para que viaje dentro del APK)
    fs.writeFileSync(path.join(raiz, 'lugares-offline.js'), JSON.stringify(compact));
    console.log('Lugares guardados:', compact.length);
})().catch(e => { console.error(e.message); process.exit(1); });
