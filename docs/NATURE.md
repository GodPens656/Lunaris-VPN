# Природные пейзажи

Встроенный инструмент imagegen создал [атлас из четырёх пейзажей](../app/compose/ui/src/commonMain/composeResources/drawable/nature_atlas.png).
В пиксельном режиме карточка и предпросмотр используют одну и ту же полосу атласа.
По умолчанию каждый пейзаж загружается из отдельного реалистичного изображения
2172×724. [Запросы для генерации](REALISTIC.md).

Из природных пейзажей только «Северное сияние» поддерживает анимацию воды.
Переключатель действует на карточке подключения и в предпросмотре.
«Закат у моря», «Лесные водопады» и «Альпийский луг» остаются статичными в обоих стилях.

[Контуры воды](../app/compose/ui/src/commonMain/composeResources/files/nature-motion.json)
заданы на сетке 640×360 для каждого изображения до обрезки по ширине.
Ключи с суффиксом `_pixel` относятся к полосам атласа с отступом в два пикселя
сверху и снизу. Для ручья порядок участков от дальнего плана к переднему
соответствует направлениям течения в `NatureMotion.kt`.

## Запрос для генерации

Create a single square pixel art sprite atlas for a landscape wallpaper selector. Exactly four distinct panoramic natural landscapes stacked vertically as four full-width horizontal strips of equal height. Each strip is an ultra-wide 4:1 panorama. The first is at y=0%-25%, second y=25%-50%, third y=50%-75%, fourth y=75%-100%. Hard cuts exactly at quarter lines. NO gutters, NO white or black dividing lines, no borders, no labels, no text, no interface, no lettering. Full bleed to the edges.
Highly polished handcrafted 16-bit pixel art scenery. Crisp stepped edges, clear silhouettes, tiny lively highlights, rich layers of receding depth, luminous skies. Use restrained individual pixel clusters and deliberate colour ramps, beautiful game background illustration. No blur. Each strip features a striking central vista around 56% of the width. Flank each scene with some darker foreground framing. Each strip has its own complete sky, horizon and foreground. No people, no structures, no flags anywhere.
TOP ROW: polar night, emerald and turquoise ribbons of aurora borealis over a snowy rugged blue fjord, a starry navy sky, dark spruce silhouettes framing a lake streaked with reflected green light.
SECOND ROW: a glowing warm pink-orange sunset sun low over a lavender ocean, honey sparkles on the gentle surf amid rugged sea stacks and coastal cliffs, a few distant soaring gulls.
THIRD ROW: serene fresh green forest valley, several graceful cascading waterfalls falling from ivy-covered cliffs into a bright turquoise pool, lush broadleaved trees framing, dappled sun, little patches of white wildflowers. 
BOTTOM ROW: sunlit golden alpine meadow of purple lupine flowers and winding stream leading to a majestic snow-capped mountain massif in warm morning light, deep blue sky and peach clouds. 
The final image has four horizontal strips, precisely equal in height, with abrupt transitions between neighbouring artworks.
