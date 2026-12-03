# Rocket TV

Reproductor de listas m3u / Xtream para Fire TV y Android TV. No incluye canales ni contenido: cada usuario carga su propia lista.

## Qué hace
- Lee listas m3u y cuentas Xtream (TV en directo, películas y series).
- Añades la lista desde el móvil: la tele muestra un QR y una dirección; la abres en el móvil, pegas la lista y pulsas Guardar.
- Guarda por dónde vas en películas y episodios y continúa en ese punto ("Seguir viendo").
- Series: pasa sola al siguiente episodio.
- En directo: arriba/abajo cambia de canal. En películas: izquierda/derecha retrocede/avanza 10 s.
- Buscador con teclado propio y resultados mientras escribes.
- Ficha de cada película o serie: sinopsis, año, género, reparto, temporadas y "Más como esto".
- Mi lista (favoritos) y "Añadidos recientemente" (cuentas Xtream).
- Audio y subtítulos desde la barra del reproductor.
- Se actualiza sola: avisa cuando hay versión nueva (también en el menú "Actualizar app").
- Arranque instantáneo: guarda la lista en el Fire Stick y la refresca en segundo plano.
- Errores claros (canal bloqueado, enlace caído, sin internet…).
- En directo: OK abre la lista de canales, ← vuelve al último canal.
- Botón Menú del mando: temporizador de apagado, audio y subtítulos.
- Cuenta en la nube (Supabase) con perfiles estilo Netflix: la lista, Mi lista y "Seguir viendo" se recuperan en cualquier Fire Stick.

## Instalar en el Fire Stick
1. Cada vez que se sube un cambio a GitHub, se compila solo (pestaña Actions).
2. El APK queda en: `https://github.com/USUARIO/rockettv/releases/latest/download/rockettv.apk`
3. En el Fire Stick, abre Downloader, escribe esa dirección e instala.
