"""Rebuild the offline index of existing app images. Does not modify image assets."""
import html
import re
from pathlib import Path
import os

from build_atlas_packs import image_path

ROOT = Path(__file__).resolve().parents[1]
def gallery_image(code, style):
    return Path(os.path.relpath(image_path(code, style), ROOT / "docs")).as_posix()

catalog = ROOT / "app/compose/ui/src/commonMain/kotlin/dev/sever/client/EuropeanLandmarks.kt"
rows = re.findall(r'AtlasLandmark\("([a-z]{2})", "([^"]+)", "([^"]+)", "([^"]+)"\)', catalog.read_text("utf-8"))
names = {k: v for k, v, _, _ in rows}
contexts = {k: v for k, _, v, _ in rows}
places = {k: v for k, _, _, v in rows}
assert len(rows) == len(places) == 54

# Start with a few visually different places, then list the rest alphabetically.
featured = ["nl", "us", "hk", "sg", "gb", "am"]
order = featured + sorted(set(places) - set(featured), key=lambda code: names[code].casefold())

header = """<!doctype html>
<html lang="ru"><head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="color-scheme" content="dark">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src 'self' file:; media-src 'self' file:; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<title>Панорамы Lunaris</title>
<style>
:root{color-scheme:dark;--base:#101b1a;--surface:#172625;--line:#364944;--fg:#e9f4f0;--muted:#a9bdb6;--mint:#8be2bd}
*{box-sizing:border-box}body{margin:0;background:var(--base);color:var(--fg);font:16px/1.5 system-ui,sans-serif}
main{width:min(1440px,100%);margin:auto;padding:clamp(20px,4vw,60px)}
header{border-bottom:1px solid var(--line);padding-bottom:22px;margin-bottom:26px}
.kicker,.iso{font:650 .73rem/1.4 ui-monospace,Consolas,monospace;letter-spacing:.13em;color:var(--mint)}
h1{font-size:clamp(2rem,4vw,3.8rem);line-height:1.04;letter-spacing:-.045em;margin:.27em 0}
p{margin:.4em 0;color:var(--muted);max-width:72ch}.tools{margin:18px 0 0;display:flex;align-items:center;gap:14px;flex-wrap:wrap}
label,output{font-size:.875rem;color:var(--muted)}input{font:inherit;background:#1f302c;color:var(--fg);border:1px solid #536a60;border-radius:8px;padding:.56em .7em;min-width:min(240px,100%)}
input:focus-visible,a:focus-visible{outline:3px solid var(--mint);outline-offset:3px}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,290px),1fr));gap:22px}
figure{margin:0;min-width:0;background:var(--surface);border:1px solid var(--line);border-radius:8px;overflow:hidden}figure:hover{border-color:#739382}
a{display:block;color:inherit;text-decoration:none}img{display:block;width:100%;height:auto;aspect-ratio:16/9;object-fit:contain;background:#20332f}
.pixel img{image-rendering:pixelated}input[type=checkbox]{min-width:0;accent-color:var(--mint);vertical-align:middle;width:1.2em;height:1.2em}
figcaption{padding:10px 14px 14px}.country{display:flex;align-items:center;justify-content:space-between;font-size:.81rem;color:var(--muted)}strong{display:block;margin-top:3px;font-size:1.12rem;line-height:1.3}
.missing{color:var(--muted);margin:38px 0}footer{margin-top:32px;padding-top:16px;color:var(--muted);font-size:.85rem;border-top:1px solid var(--line)}[hidden]{display:none!important}
</style></head>
<body><main><header><span class="kicker">LUNARIS / АТЛАС</span><h1>Панорамы стран</h1>
<p>54 места из карточки подключения. Нажмите на картинку, чтобы открыть её в полном разрешении.</p>
<div class="tools" id="tools" hidden><label for="q">Найти</label><input id="q" type="search" placeholder="Город, страна, объект или код" autocomplete="off"><output id="count" for="q" aria-live="polite"></output>
<label><input id="pixel" type="checkbox"> Пиксельный режим</label></div>
</header><section class="grid" aria-label="Галерея стран и регионов">
"""
items = []
for i, code in enumerate(order):
    country, place, setting = html.escape(names[code]), html.escape(places[code]), html.escape(contexts[code])
    path = gallery_image(code, "realistic")
    pixel = gallery_image(code, "pixel")
    items.append(f'<figure><a href="{path}" aria-label="{country}: {place}"><img width="1672" height="941" src="{path}" data-photo="{path}" data-pixel="{pixel}" alt="{place}, {country}" loading="{"eager" if i < 3 else "lazy"}" decoding="async"><figcaption><span class="country"><span>{country} · {setting}</span><span class="iso">{code.upper()}</span></span><strong>{place}</strong></figcaption></a></figure>')
footer = """</section><p id="missing" class="missing" hidden>Ничего не найдено. Попробуйте другое название или двухбуквенный код.</p>
<footer>Реалистичные иллюстрации 1672 × 941 · Пиксельные рисунки 640 × 360
<a style="color:var(--mint)" href="landmark-motion-demo.mp4">Анимация воды в пиксельном режиме (MP4)</a></footer>
</main><script>
const search=document.querySelector('#q'), cards=Array.from(document.querySelectorAll('figure')), out=document.querySelector('#count');
const norm=s=>s.toLocaleLowerCase('ru').replace(/ё/g,'е').trim();
function filter(){let count=0; const query=norm(search.value); for(const card of cards){const txt=[...card.querySelectorAll('.country,.iso,strong')].map(e=>e.textContent).join(' '); card.hidden=!norm(txt).includes(query);if(!card.hidden) count++;}out.textContent=count+' / '+cards.length;document.querySelector('#missing').hidden=!!count;}
document.querySelector('#tools').hidden=false;search.addEventListener('input',filter);filter();
const pixel=document.querySelector('#pixel');
function changeStyle(){
  document.body.classList.toggle('pixel',pixel.checked);
  for(const image of document.images){
    const path=pixel.checked ? image.dataset.pixel : image.dataset.photo;
    image.src=path;
    image.parentElement.href=path;
  }
}
pixel.addEventListener('change',changeStyle);
if(pixel.checked) changeStyle();
</script></body></html>
"""
(ROOT / "docs/landmark-gallery.html").write_text(header + "\n".join(items) + "\n" + footer, encoding="utf-8")
