#!/usr/bin/env python3
"""
Organiza listas m3u públicas para Rocket TV:
- categorías en español y en un orden fijo,
- quita canales repetidos (se queda con el mejor que funcione),
- quita los enlaces muertos,
- separa los canales que solo se ven desde España,
- limpia los nombres.

Uso: python organizar_lista.py CARPETA_DE_SALIDA
Se ejecuta cada día en GitHub (ver .github/workflows/lista.yml).
"""
import concurrent.futures as cf
import json
import os
import re
import socket
import ssl
import sys
import unicodedata
import urllib.error
import urllib.request

# (dirección, nombre del archivo de salida, título)
LISTAS = [
    ("https://iptv-org.github.io/iptv/countries/es.m3u", "espana.m3u", "España"),
]

UA = ("Mozilla/5.0 (Linux; Android 9; AFTMM Build/PS7633) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")

ORDEN = [
    "Generalistas", "Noticias", "Deportes", "Cine y series", "Infantil", "Música",
    "Entretenimiento", "Documentales y cultura", "Autonómicas y locales",
    "Religión", "Institucionales", "Otros", "Solo desde España",
]

# Canales nacionales, en el orden en que se muestran (nombre ya normalizado).
NACIONALES = [
    "la 1", "la 2", "antena 3", "cuatro", "telecinco", "lasexta", "la sexta", "24h",
    "canal 24 horas", "clan", "teledeporte", "trece", "neox", "nova", "mega", "atreseries",
    "fdf", "energy", "divinity", "be mad", "bemad", "boing", "dmax", "dkiss", "ten",
    "paramount network", "gol", "gol play", "real madrid tv", "el toro tv", "disney channel",
    "tve internacional", "tve", "rtve", "star tve", "dkiss", "bom cine", "squirrel",
]
NAC_POS = {n: i for i, n in enumerate(NACIONALES)}

# Pistas de cadenas autonómicas y locales.
REGIONAL = [
    "3cat", "tv3", "33 ", "super3", "canal sur", "andalucia tv", "telemadrid", "la otra",
    "a punt", "apunt", "ib3", "tpa", "rtpa", "cmm", "castilla-la mancha", "castilla la mancha",
    "aragon", "tvg", "galicia", "etb", "eitb", "7 region", "7rm", "la 7", "cyl", "castilla y leon",
    "canarias", "extremadura", "navarra", "nafarroa", "rioja", "cantabria", "asturias", "murcia",
    "valencia", "valencian", "mallorca", "menorca", "ibiza", "eivissa", "beteve", "barcelona",
    "madrid", "sevilla", "malaga", "cordoba", "granada", "cadiz", "huelva", "almeria", "jaen",
    "bilbao", "donostia", "gipuzkoa", "bizkaia", "zaragoza", "huesca", "teruel", "lleida",
    "girona", "tarragona", "alicante", "castellon", "elche", "levante", "mediterraneo",
    "ceuta", "melilla", "leon", "salamanca", "burgos", "valladolid", "vigo", "coruna", "santiago",
    "ourense", "lugo", "pontevedra", "tenerife", "gran canaria", "lanzarote", "fuerteventura",
    "la palma", "marina", "local", "popular tv", "pirineus", "costa", "comarca", "condado",
    "canaria", "catalunya", "emporda", "safor", "vinalopo", "vall", "ribera", "aranda", "marbella",
    "estepona", "antequera", "terrassa", "ganes", "donana", "mancha", "bailen", "loma", "maestrat",
    "mataro", "penedes", "hospitalet", "cardedeu", "linares", "goiena", "piera", "norte",
]

# Nombres típicos de teles locales (para las que la lista no trae categoría).
LOCAL = re.compile(r"\b(tv|tele\w*|television|televisio|canal|rtv|ptv|punt|radio)\b")

CATEGORIAS = {
    "news": "Noticias", "business": "Noticias", "weather": "Noticias",
    "sports": "Deportes",
    "movies": "Cine y series", "series": "Cine y series", "classic": "Cine y series",
    "kids": "Infantil", "animation": "Infantil", "family": "Infantil",
    "music": "Música",
    "entertainment": "Entretenimiento", "comedy": "Entretenimiento", "lifestyle": "Entretenimiento",
    "cooking": "Entretenimiento", "shop": "Entretenimiento", "auto": "Entretenimiento",
    "outdoor": "Entretenimiento", "relax": "Entretenimiento",
    "documentary": "Documentales y cultura", "education": "Documentales y cultura",
    "science": "Documentales y cultura", "culture": "Documentales y cultura",
    "travel": "Documentales y cultura",
    "religious": "Religión",
    "legislative": "Institucionales",
}
TEMATICAS = {"Noticias", "Deportes", "Infantil", "Música", "Cine y series"}


def sin_acentos(s):
    return "".join(c for c in unicodedata.normalize("NFD", s) if unicodedata.category(c) != "Mn")


def limpiar_nombre(nombre):
    """Quita (720p), [Geo-blocked], [Not 24/7]… del nombre que se ve en la tele."""
    n = re.sub(r"\[[^\]]*\]", "", nombre)
    n = re.sub(r"\([^)]*\)", "", n)  # (720p), (Spain), (Germany)…
    return re.sub(r"\s+", " ", n).strip(" -·")


def clave(nombre):
    """Nombre normalizado para detectar repetidos y reconocer canales."""
    n = sin_acentos(limpiar_nombre(nombre)).lower()
    n = re.sub(r"\([^)]*\)", "", n)
    n = re.sub(r"\b(hd|fhd|uhd|sd|4k)\b", "", n)
    return re.sub(r"\s+", " ", n).strip()


def resolucion(nombre):
    m = re.search(r"\((\d{3,4})[pi]\)", nombre)
    return int(m.group(1)) if m else 0


def leer(url):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as r:
        return r.read().decode("utf-8", "replace")


def parsear(texto):
    canales, actual, opciones = [], None, []
    for linea in texto.splitlines():
        linea = linea.strip()
        if linea.startswith("#EXTINF"):
            attrs = dict(re.findall(r'([\w-]+)="([^"]*)"', linea))
            coma = linea.find(",", linea.rfind('"') if '"' in linea else 0)
            nombre = linea[coma + 1:].strip() if coma >= 0 else ""
            actual, opciones = {"nombre": nombre, "attrs": attrs}, []
        elif linea.startswith("#EXTVLCOPT") and actual is not None:
            opciones.append(linea)
        elif linea and not linea.startswith("#") and actual is not None:
            actual["url"] = linea
            actual["opciones"] = opciones
            canales.append(actual)
            actual = None
    return canales


def cabeceras(c):
    h = {"User-Agent": UA}
    for o in c.get("opciones", []):
        k, _, v = o.split(":", 1)[1].partition("=")
        k = k.strip().lower()
        if k == "http-user-agent" and v:
            h["User-Agent"] = v.strip()
        elif k in ("http-referrer", "http-referer") and v:
            h["Referer"] = v.strip()
    return h


def comprobar(c):
    """'ok', 'geo' (prohibido desde aquí), 'muerto' o 'duda' (no se pudo saber: se conserva)."""
    url = c["url"]
    try:
        req = urllib.request.Request(url, headers=cabeceras(c))
        ctx = ssl.create_default_context()
        with urllib.request.urlopen(req, timeout=12, context=ctx) as r:
            datos = r.read(4096)
            tipo = (r.headers.get("Content-Type") or "").lower()
            if b"#EXTM3U" in datos or "mpegurl" in tipo or "video" in tipo or "octet-stream" in tipo:
                return "ok"
            if b"<html" in datos.lower():
                return "muerto"
            return "duda"
    except urllib.error.HTTPError as e:
        if e.code in (401, 403, 451):
            return "geo"
        if e.code in (404, 410):
            return "muerto"
        return "duda"
    except urllib.error.URLError as e:
        r = e.reason
        if isinstance(r, socket.gaierror) or isinstance(r, ConnectionRefusedError):
            return "muerto"
        return "duda"
    except (socket.timeout, TimeoutError):
        return "duda"
    except Exception:
        return "duda"


def categoria(c, estado):
    base = clave(c["nombre"])
    grupos = [g.strip().lower() for g in c["attrs"].get("group-title", "").split(";") if g.strip()]
    tematica = next((CATEGORIAS[g] for g in grupos if g in CATEGORIAS), None)
    geo = "geo-blocked" in c["nombre"].lower() or estado == "geo"
    if geo:
        return "Solo desde España"
    if base in NAC_POS or base.startswith("tve internacional"):
        return tematica if tematica in TEMATICAS else "Generalistas"
    if base.startswith("pluto tv") or "x pluto" in base:
        return tematica or "Cine y series"
    if any(p in base + " " for p in REGIONAL):
        return "Autonómicas y locales"
    if tematica:
        return tematica
    if "general" in grupos or LOCAL.search(base):
        return "Autonómicas y locales"
    return "Otros"


def organizar(url):
    canales = parsear(leer(url))
    with cf.ThreadPoolExecutor(max_workers=48) as ex:
        estados = list(ex.map(comprobar, canales))
    resumen = {"total": len(canales), "muertos": 0, "repetidos": 0, "por_categoria": {}}
    elegidos = {}
    for c, est in zip(canales, estados):
        if est == "muerto":
            resumen["muertos"] += 1
            continue
        c["estado"] = est
        c["categoria"] = categoria(c, est)
        k = clave(c["nombre"]) or c["url"]
        # Mejor: que funcione, que no esté geobloqueado y con más resolución.
        geo_tag = "geo-blocked" in c["nombre"].lower()
        puntos = ({"ok": 3, "duda": 2, "geo": 1}[est], not geo_tag, resolucion(c["nombre"]))
        previo = elegidos.get(k)
        if previo is None or puntos > previo[0]:
            if previo is not None:
                resumen["repetidos"] += 1
            elegidos[k] = (puntos, c)
        else:
            resumen["repetidos"] += 1
    finales = [c for _, c in elegidos.values()]

    def orden(c):
        k = clave(c["nombre"])
        return (ORDEN.index(c["categoria"]), NAC_POS.get(k, 999), sin_acentos(k))

    finales.sort(key=orden)
    lineas = ["#EXTM3U"]
    for c in finales:
        a = c["attrs"]
        partes = ["#EXTINF:-1"]
        if a.get("tvg-id"):
            partes.append(f'tvg-id="{a["tvg-id"]}"')
        if a.get("tvg-logo"):
            partes.append(f'tvg-logo="{a["tvg-logo"]}"')
        partes.append(f'group-title="{c["categoria"]}"')
        lineas.append(" ".join(partes) + "," + limpiar_nombre(c["nombre"]))
        lineas.extend(c.get("opciones", []))
        lineas.append(c["url"])
        resumen["por_categoria"][c["categoria"]] = resumen["por_categoria"].get(c["categoria"], 0) + 1
    resumen["final"] = len(finales)
    resumen["funcionan"] = sum(1 for c in finales if c["estado"] == "ok")
    return "\n".join(lineas) + "\n", resumen


def main():
    salida = sys.argv[1] if len(sys.argv) > 1 else "salida"
    os.makedirs(salida, exist_ok=True)
    informe = {}
    for url, archivo, titulo in LISTAS:
        texto, resumen = organizar(url)
        with open(os.path.join(salida, archivo), "w", encoding="utf-8") as f:
            f.write(texto)
        informe[titulo] = resumen
        print(titulo, json.dumps(resumen, ensure_ascii=False))
    with open(os.path.join(salida, "resumen.json"), "w", encoding="utf-8") as f:
        json.dump(informe, f, ensure_ascii=False, indent=2)
    with open(os.path.join(salida, "README.md"), "w", encoding="utf-8") as f:
        f.write("# Listas organizadas de Rocket TV\n\nSe rehacen solas cada día. Ver resumen.json.\n")


if __name__ == "__main__":
    main()
