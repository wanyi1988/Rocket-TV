#!/usr/bin/env python3
"""
Lista de películas de dominio público de Internet Archive (archive.org), por géneros,
para Rocket TV. Cada película es un enlace directo a su vídeo .mp4.

Uso: python peliculas_archive.py CARPETA_DE_SALIDA
Se ejecuta cada día en GitHub junto a las listas de canales.
"""
import concurrent.futures as cf
import json
import os
import re
import sys
import urllib.parse
import urllib.request

UA = "RocketTV/1.0 (lista personal; github.com/wanyi1988/Rocket-TV)"
POR_GENERO = 60
MAX_BYTES = 4_000_000_000

BASE = ("mediatype:(movies) AND -collection:(stream_only) AND "
        "-subject:(sex OR sexo OR erotic OR erotica OR adult OR nudity OR sexploitation OR exploitation OR porn)")
# Fuera: contenido para adultos y títulos desagradables.
EXCLUIR = re.compile(r"(?i)\b(sex\w*|sexo|erot\w*|porn\w*|nud\w*|naked|xxx|emmanuelle|molest\w*|colegialas|"
                     r"strip\w*|playboy|adult\w*|desnud\w*|lust|seduc\w*|vice|pleasure|placer)\b")
# Hasta 1977: lo publicado en EE. UU. sin renovar los derechos suele ser de dominio público.
ANIO_MAX = 1977
# (categoría, búsqueda). Se reparten en este orden: cada película va a la primera categoría
# que la encuentra; "Más vistas" se queda con las que no estén en ninguna otra.
GENEROS = [
    # Clásicos libres (de EE. UU.) con subtítulos o doblaje en español. Las películas
    # españolas o latinoamericanas de esos años no son de dominio público.
    ("En español", f"collection:(feature_films) AND title:(\"spanish subtitles\" OR subtitulada OR subtitulos "
                   f"OR subtítulos OR doblada OR doblaje OR \"en español\" OR castellano OR VOSE) AND {BASE}"),
    ("Cine negro", f"collection:(feature_films) AND subject:(\"film noir\" OR noir) AND {BASE}"),
    ("Ciencia ficción y terror", f"collection:(SciFi_Horror) AND {BASE}"),
    ("Western", f"collection:(feature_films) AND subject:(western OR westerns) AND {BASE}"),
    ("Comedia", f"collection:(feature_films) AND subject:(comedy) AND {BASE}"),
    ("Cine mudo", f"collection:(silent_films) AND {BASE}"),
    ("Dibujos animados clásicos", f"collection:(classic_cartoons) AND {BASE}"),
    ("Más vistas", f"collection:(feature_films) AND {BASE}"),
]
ORDEN_SALIDA = ["Más vistas", "En español", "Comedia", "Western", "Cine negro",
                "Ciencia ficción y terror", "Cine mudo", "Dibujos animados clásicos"]


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def buscar(q, n):
    params = urllib.parse.urlencode([
        ("q", q), ("fl[]", "identifier"), ("fl[]", "title"), ("fl[]", "year"), ("fl[]", "subject"),
        ("sort[]", "downloads desc"), ("rows", str(n)), ("page", "1"), ("output", "json"),
    ])
    try:
        return get("https://archive.org/advancedsearch.php?" + params)["response"]["docs"]
    except Exception as e:
        print("búsqueda fallida:", q, e)
        return []


def mejor_video(ident):
    """Enlace al .mp4 principal de la película (o None si no tiene o está partida en trozos)."""
    try:
        meta = get(f"https://archive.org/metadata/{urllib.parse.quote(ident)}")
    except Exception:
        return None
    if meta.get("is_dark") or meta.get("metadata", {}).get("access-restricted-item"):
        return None

    def tam(f):
        try:
            return int(f.get("size", 0))
        except (TypeError, ValueError):
            return 0

    mp4 = [f for f in meta.get("files", [])
           if f.get("name", "").lower().endswith(".mp4") and 0 < tam(f) < MAX_BYTES
           and not re.search(r"trailer|sample|preview", f.get("name", ""), re.I)]
    if not mp4:
        return None
    # Muchas películas vienen en varias calidades del mismo vídeo; si hay demasiados .mp4
    # grandes distintos, suele ser una película partida en trozos: se descarta.
    originales = [f for f in mp4 if f.get("source") == "original"]
    if len(originales) > 2:
        return None
    mp4.sort(key=tam, reverse=True)
    elegido = mp4[0]
    return f"https://archive.org/download/{urllib.parse.quote(ident)}/{urllib.parse.quote(elegido['name'])}"


def limpiar_titulo(t):
    t = t if isinstance(t, str) else (t[0] if t else "")
    t = re.sub(r"\s+", " ", t).strip()
    return t[:90]


def aceptable(d):
    titulo = limpiar_titulo(d.get("title", ""))
    sujeto = d.get("subject", "")
    sujeto = " ".join(sujeto) if isinstance(sujeto, list) else str(sujeto)
    if EXCLUIR.search(titulo) or EXCLUIR.search(sujeto):
        return False
    anio = str(d.get("year", "") or "")[:4]
    if anio.isdigit() and int(anio) > ANIO_MAX:
        return False
    return True


def clave_titulo(d):
    t = limpiar_titulo(d.get("title", "")).lower()
    t = re.sub(r"\(.*?\)|\[.*?\]", "", t)
    return re.sub(r"[^a-z0-9áéíóúñü]+", "", t)


def main():
    salida = sys.argv[1] if len(sys.argv) > 1 else "salida"
    os.makedirs(salida, exist_ok=True)
    asignadas = {}   # identifier -> (género, doc)
    vistos = set()   # títulos ya usados (para no repetir la misma película)
    for genero, q in GENEROS:
        docs = buscar(q, POR_GENERO * 4)
        n = 0
        for d in docs:
            ident = d.get("identifier")
            if not ident or ident in asignadas or not aceptable(d):
                continue
            k = clave_titulo(d)
            if k and k in vistos:
                continue
            vistos.add(k)
            asignadas[ident] = (genero, d)
            n += 1
            if n >= POR_GENERO * 2:  # margen para las que no tengan vídeo válido
                break

    with cf.ThreadPoolExecutor(max_workers=12) as ex:
        enlaces = dict(zip(asignadas.keys(), ex.map(mejor_video, asignadas.keys())))

    por_genero = {g: [] for g in ORDEN_SALIDA}
    for ident, (genero, d) in asignadas.items():
        url = enlaces.get(ident)
        if not url or len(por_genero[genero]) >= POR_GENERO:
            continue
        titulo = limpiar_titulo(d.get("title", ident))
        anio = str(d.get("year", "") or "")[:4]
        if anio.isdigit() and anio not in titulo:
            titulo = f"{titulo} ({anio})"
        por_genero[genero].append((titulo, ident, url))

    lineas = ["#EXTM3U"]
    resumen = {}
    for g in ORDEN_SALIDA:
        pelis = por_genero[g]
        resumen[g] = len(pelis)
        for titulo, ident, url in pelis:
            logo = f"https://archive.org/services/img/{urllib.parse.quote(ident)}"
            lineas.append(f'#EXTINF:-1 tvg-logo="{logo}" group-title="{g}",{titulo.replace(",", " ")}')
            lineas.append(url)
    with open(os.path.join(salida, "peliculas.m3u"), "w", encoding="utf-8") as f:
        f.write("\n".join(lineas) + "\n")
    print("Películas", json.dumps({"total": sum(resumen.values()), "por_categoria": resumen}, ensure_ascii=False))
    # Añadir al resumen general
    ruta = os.path.join(salida, "resumen.json")
    try:
        with open(ruta, encoding="utf-8") as f:
            informe = json.load(f)
    except Exception:
        informe = {}
    informe["Películas"] = {"final": sum(resumen.values()), "por_categoria": resumen}
    with open(ruta, "w", encoding="utf-8") as f:
        json.dump(informe, f, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
