# Реалистичные фоны Lunaris

Для генерации использован встроенный ImageGen. Каждый из 54 пиксельных оригиналов (теперь в `assets/panorama-packs/src/pixel/`) передан отдельно. Для четырёх природных пейзажей источником был `drawable/nature_atlas.png`. Для ночной ратуши взяты `drawable/hall_phone.png` и `drawable/hall_desktop.png`, для дневной — соответствующие новые ночные изображения. Исходные реалистичные изображения были сохранены как JPEG с качеством 93. В приложении 54 панорамы стран конвертированы в WebP высокого качества с индивидуальной проверкой каждой иллюстрации; разрешение, композиция и расположение водных масок не изменены. Общие фоны ратуши и природы остались JPEG.

В установщике остаются 12 реалистичных изображений стран; 42 других фото и 54 пиксельные панорамы вынесены без изменения байтов. [Состав пакетов и публикация](ATLAS-PACKS.md).

## Панорамы стран

Use case: sketch-to-render. Recreate the attached pixel-art panorama as an exceptionally realistic full-resolution travel photograph, wide 16:9 horizontal, 2560×1440 if possible, full bleed. Strictly match the reference camera position, framing, all landmarks, architecture, sky, lighting, colors, shoreline contours and water placement. The shoreline is used for a water mask. Preserve composition precisely. Actual natural photographic textures in stone, trees, water and clouds, beautiful natural twilight light, very fine detail, smooth tonal gradients, real lens. No pixel art, no illustration, no painted or game look, no lettering, no captions or UI, no overlays or borders.

## realistic_hall_phone.jpg

Use case: sketch-to-render. Recreate this illustration as a photorealistic full resolution night photograph, 2:1 wide horizontal, 2560x1280. Preserve exact layout of reference including large amount of dark negative space. Neoclassical town hall lit windows beside a Nordic lake at night with dark pine trees, mountains, subtle teal aurora and crescent moon on right. Town hall roof apex exactly on the left at 16% of width and 51% of height, water below 83% of height. IMPORTANT remove the mast from the building, leave the sky above the roof empty, no flagpole or flag, those are added later. Fine natural details, real stone and trees, subtle reflections, photographic night sky. No illustration, no pixel art, no text, no UI.

## realistic_hall_desktop.jpg

Use case: sketch-to-render. Recreate this illustration as a photorealistic full resolution night photograph, 3:1 ultra-wide horizontal, 2880x960. Preserve exact layout of reference including large amount of dark negative space. Neoclassical town hall lit windows beside a Nordic lake at night with dark pine trees, mountains, subtle teal aurora and crescent moon on right. Town hall roof apex exactly centered at 50% width, 50% height, water below 88% of height. IMPORTANT remove the mast from the building, leave the sky above the roof empty, no flagpole or flag, those are added later. Fine natural details, real stone and trees, subtle reflections, photographic night sky. No illustration, no pixel art, no text, no UI.

## realistic_aurora.jpg

Use case: sketch-to-render. Output a SINGLE ultra-wide 3:1 landscape photograph at full resolution, 2880x960, edge to edge. Recreate ONLY the top strip of the reference as a breathtaking real nature photograph. Emerald northern lights above snowy fjord at night, spruce trees framing, mountains and aurora reflected in the lake. Match that strip's composition and colors. Natural photographic textures, depth and lighting. One scene only, no grid, no other panels, no people, no structures, no text or UI, no illustration or pixel art.

## realistic_sunset.jpg

Use case: sketch-to-render. Output a SINGLE ultra-wide 3:1 landscape photograph at full resolution, 2880x960, edge to edge. Recreate ONLY the second strip of the reference as a breathtaking real nature photograph. Pink orange sunset over sea between coastal cliffs and sea stacks, surf reflecting golden light, distant gulls. Match that strip's composition and colors. Natural photographic textures, depth and lighting. One scene only, no grid, no other panels, no people, no structures, no text or UI, no illustration or pixel art.

## realistic_waterfalls.jpg

Use case: sketch-to-render. Output a SINGLE ultra-wide 3:1 landscape photograph at full resolution, 2880x960, edge to edge. Recreate ONLY the third strip of the reference as a breathtaking real nature photograph. Cascading waterfalls over mossy forest cliffs into turquoise pool, lush green leaves framing, dappled sun, white wildflowers. Match that strip's composition and colors. Natural photographic textures, depth and lighting. One scene only, no grid, no other panels, no people, no structures, no text or UI, no illustration or pixel art.

## realistic_meadow.jpg

Use case: sketch-to-render. Output a SINGLE ultra-wide 3:1 landscape photograph at full resolution, 2880x960, edge to edge. Recreate ONLY the bottom strip of the reference as a breathtaking real nature photograph. Golden alpine meadow with purple lupines, winding stream and snow capped mountain peaks, blue sky and peach clouds. Match that strip's composition and colors. Natural photographic textures, depth and lighting. One scene only, no grid, no other panels, no people, no structures, no text or UI, no illustration or pixel art.

## realistic_hall_phone_day.jpg

Use case: lighting-weather. Create the daytime version of the supplied realistic night photo. Keep its exact dimensions, 2:1, 1774x887 wide frame and identical placement of all features, same roof and waterline. Early morning sunlight on the Nordic town hall, rich blue sky with a few soft clouds, soft warm light, reflections in deep teal lake, green pines and distant layers of mountains. No stars, no moon, no aurora, no people, no flag, no flagpole or mast. Empty sky above the roof. Full bleed photorealistic landscape photography. No text, no interface.

## realistic_hall_desktop_day.jpg

Use case: lighting-weather. Create the daytime version of the supplied realistic night photo. Keep its exact dimensions, 3:1, 2172x724 wide frame and identical placement of all features, same roof and waterline. Early morning sunlight on the Nordic town hall, rich blue sky with a few soft clouds, soft warm light, reflections in deep teal lake, green pines and distant layers of mountains. No stars, no moon, no aurora, no people, no flag, no flagpole or mast. Empty sky above the roof. Full bleed photorealistic landscape photography. No text, no interface.
