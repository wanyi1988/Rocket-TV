#!/usr/bin/env python3
"""
Organiza listas m3u públicas para Rocket TV, una por país:
- categorías en español y en un orden fijo (las cadenas principales arriba),
- quita canales repetidos (se queda con el mejor que funcione),
- quita los enlaces muertos,
- separa los canales geobloqueados,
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

UA = ("Mozilla/5.0 (Linux; Android 9; AFTMM Build/PS7633) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")

# ---------------------------------------------------------------- países

PAISES = [
    {
        "pais": "España",
        "archivo": "espana.m3u",
        "fuentes": ["https://iptv-org.github.io/iptv/countries/es.m3u"],
        "locales": "Autonómicas y locales",
        # Cadenas principales, en el orden en que se muestran (nombre normalizado).
        "nacionales": [
            "la 1", "la 2", "antena 3", "cuatro", "telecinco", "lasexta", "la sexta", "24h",
            "24 horas", "canal 24 horas", "clan", "teledeporte", "trece", "neox", "nova", "mega",
            "atreseries", "fdf", "energy", "divinity", "be mad", "bemad", "boing", "dmax", "dkiss",
            "ten", "paramount network", "gol", "gol play", "real madrid tv", "el toro tv",
            "disney channel", "tve internacional", "tve internacional europe",
            "tve internacional america", "star tve", "tve star", "bom cine", "squirrel",
        ],
        "regional": [
            "3cat", "tv3", "33 ", "super3", "sx3", "esport3", "canal sur", "andalucia tv", "telemadrid",
            "la otra", "a punt", "apunt", "ib3", "tpa", "rtpa", "cmm", "castilla-la mancha",
            "castilla la mancha", "aragon", "tvg", "galicia", "etb", "eitb", "7 region", "7rm", "la 7",
            "cyl", "castilla y leon", "canaria", "extremadura", "navarra", "nafarroa", "rioja",
            "cantabria", "asturias", "murcia", "valencia", "mallorca", "menorca", "ibiza", "eivissa",
            "beteve", "barcelona", "madrid", "sevilla", "malaga", "cordoba", "granada", "cadiz",
            "huelva", "almeria", "jaen", "bilbao", "donostia", "gipuzkoa", "bizkaia", "zaragoza",
            "huesca", "teruel", "lleida", "girona", "tarragona", "alicante", "castellon", "elche",
            "levante", "mediterraneo", "ceuta", "melilla", "leon", "salamanca", "burgos",
            "valladolid", "vigo", "coruna", "santiago", "ourense", "lugo", "pontevedra", "tenerife",
            "lanzarote", "fuerteventura", "la palma", "marina", "local", "popular tv", "pirineus",
            "costa", "comarca", "catalunya", "emporda", "safor", "vinalopo", "vall", "ribera",
            "aranda", "marbella", "estepona", "antequera", "terrassa", "ganes", "donana", "mancha",
            "bailen", "loma", "maestrat", "mataro", "penedes", "hospitalet", "cardedeu", "linares",
            "goiena", "piera", "norte", "101tv", "ptv ",
        ],
    },
    {
        "pais": "Portugal",
        "archivo": "portugal.m3u",
        # Primero los enlaces oficiales de las cadenas (RTP, SIC, TVI…), luego iptv-org.
        "fuentes": ["tools/fuentes/portugal_oficial.m3u", "https://iptv-org.github.io/iptv/countries/pt.m3u"],
        "locales": "Regionales y locales",
        "nacionales": [
            "rtp 1", "rtp1", "rtp 2", "rtp2", "sic", "tvi", "rtp 3", "rtp3", "sic noticias",
            "cnn portugal", "tvi 24", "tvi24", "cmtv", "rtp africa", "rtp internacional",
            "rtp memoria", "sic internacional", "tvi internacional", "porto canal", "canal 11",
            "a bola tv", "sport tv", "benfica tv", "sporting tv", "fc porto tv", "kuriakos tv",
            "canal q", "euronews portugues", "euronews pt", "rtp i", "tvi reality",
        ],
        "regional": [
            "acores", "madeira", "porto", "lisboa", "braga", "coimbra", "algarve", "minho",
            "alentejo", "regiao", "local", "rtp acores", "rtp madeira",
        ],
    },
    {
        "pais": "Brasil",
        "archivo": "brasil.m3u",
        "fuentes": ["https://iptv-org.github.io/iptv/countries/br.m3u"],
        "locales": "Regionales y locales",
        "nacionales": [
            "globo", "tv globo", "rede globo", "sbt", "record", "record tv", "band", "tv band",
            "redetv", "rede tv", "tv cultura", "cultura", "tv brasil", "tv gazeta", "gazeta",
            "globonews", "globo news", "cnn brasil", "bandnews", "band news", "record news",
            "jovem pan news", "sbt news", "tv camara", "tv senado", "canal futura", "futura",
            "rede vida", "cancao nova", "tv aparecida",
        ],
        "regional": [
            "sao paulo", "rio", "minas", "bahia", "parana", "santa catarina", "goias", "ceara",
            "pernambuco", "amazonas", "para ", "maranhao", "piaui", "paraiba", "alagoas", "sergipe",
            "espirito santo", "mato grosso", "tocantins", "rondonia", "acre", "amapa", "roraima",
            "rio grande", "brasilia", "df", "regional", "local", "interior", "norte", "nordeste",
        ],
    },
]

# Listas temáticas de todo el mundo: dentro, se ordenan por país.
TEMATICAS_MUNDO = [
    {
        "pais": "Deportes",
        "archivo": "deportes.m3u",
        "fuentes": ["https://iptv-org.github.io/iptv/categories/sports.m3u"],
        "agrupar": "pais",
        "primero": ["España", "Portugal", "Brasil", "Cabo Verde"],
    },
]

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

# Canales de noticias conocidos (por si la lista no lo indica).
NOTICIAS_NOMBRES = {
    "24h", "24 horas", "canal 24 horas", "rtp 3", "rtp3", "sic noticias", "cnn portugal", "cmtv",
    "tvi 24", "tvi24", "euronews pt", "euronews portugues", "globonews", "globo news", "cnn brasil",
    "record news", "bandnews", "band news", "sbt news", "jovem pan news",
}

# Nombres típicos de teles locales (para las que la lista no trae categoría).
LOCAL = re.compile(r"\b(tv|tele\w*|television|televisio|televisao|canal|rtv|ptv|punt|radio|rede)\b")


def nombre_pais(codigo):
    """Código de país (es, pt, br…) → nombre en español."""
    try:
        from babel import Locale
        return Locale("es").territories.get(codigo.upper()) or "Internacional"
    except Exception:
        return {"ES": "España", "PT": "Portugal", "BR": "Brasil", "CV": "Cabo Verde"}.get(codigo.upper(), "Internacional")


def pais_de(c):
    tid = c["attrs"].get("tvg-id", "")
    m = re.search(r"\.([a-z]{2})(?:@|$)", tid)
    if m:
        return nombre_pais(m.group(1))
    tc = c["attrs"].get("tvg-country", "").split(";")[0].strip()
    return nombre_pais(tc) if len(tc) == 2 else "Internacional"


# Canales de pago que a veces se cuelan en las listas públicas como retransmisiones sin
# permiso (servidores con solo una IP, dyndns o "proxies"). No se incluyen.
PAGO = re.compile(r"\b(dazn|eurosport|movistar|m\+|laliga|liga de campeones|axn|tnt|amc|sundance|"
                  r"antena 3|telecinco|cuatro|lasexta|la sexta|mega|nova|neox|fdf|boing|dmax|"
                  r"calle 13|cosmo|syfy|hollywood|tcm|fox|nat ?geo|national geographic|"
                  r"discovery|disney|nickelodeon|cartoon network|espn|sky|bein|sport ?tv|premiere|"
                  r"sportv|telecine|hbo|playboy|star (movies|channel|comedy|crime|life)|"
                  r"sic (mulher|radical|caras|k)|tvi (ficcao|ficção)|v\+ ?tvi|mcm|canal ?\+|eleven|"
                  r"benfica tv|sporting tv|porto canal\+|btv|history|odisea|historia|cine ?mundo)")
HOST_SOSPECHOSO = re.compile(r"^https?://(\d{1,3}(\.\d{1,3}){3}|[^/]*(ddns|dyndns|no-ip|duckdns|onrender)[^/]*)(:\d+)?/"
                             r"|proxy\d*\.php|stmify|voxel-tv|mcquack|vavoo|"
                             r"raw\.githubusercontent\.com/.*\.m3u8")


def pirata(c):
    return bool(PAGO.search(clave(c["nombre"]))) and bool(HOST_SOSPECHOSO.search(c["url"]))


def orden_categorias(cfg):
    if cfg.get("agrupar") == "pais":
        return None  # se ordena aparte
    return ["Generalistas", "Noticias", "Deportes", "Cine y series", "Infantil", "Música",
            "Entretenimiento", "Documentales y cultura", cfg["locales"], "Religión",
            "Institucionales", "Otros", f"Solo desde {cfg['pais']}"]


# ---------------------------------------------------------------- utilidades

def sin_acentos(s):
    return "".join(c for c in unicodedata.normalize("NFD", s) if unicodedata.category(c) != "Mn")


def limpiar_nombre(nombre):
    """Quita (720p), (Spain), [Geo-blocked], [Not 24/7]… del nombre que se ve en la tele."""
    n = re.sub(r"\[[^\]]*\]", "", nombre)
    n = re.sub(r"\([^)]*\)", "", n)
    return re.sub(r"\s+", " ", n).strip(" -·")


def clave(nombre):
    """Nombre normalizado para detectar repetidos y reconocer canales."""
    n = sin_acentos(limpiar_nombre(nombre)).lower()
    n = re.sub(r"\b(hd|fhd|uhd|sd|4k)\b", "", n)
    return re.sub(r"\s+", " ", n).strip()


def resolucion(nombre):
    m = re.search(r"\((\d{3,4})[pi]\)", nombre)
    return int(m.group(1)) if m else 0


def leer(url):
    if not url.startswith("http"):  # archivo del propio repositorio
        with open(url, encoding="utf-8") as f:
            return f.read()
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
    try:
        req = urllib.request.Request(c["url"], headers=cabeceras(c))
        with urllib.request.urlopen(req, timeout=12, context=ssl.create_default_context()) as r:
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
        if isinstance(e.reason, (socket.gaierror, ConnectionRefusedError)):
            return "muerto"
        return "duda"
    except Exception:
        return "duda"


def categoria(c, estado, cfg, nac_pos):
    if cfg.get("agrupar") == "pais":
        if "geo-blocked" in c["nombre"].lower() or estado == "geo":
            return "Pueden no verse (geobloqueo)"
        return pais_de(c)
    base = clave(c["nombre"])
    grupos = [g.strip().lower() for g in c["attrs"].get("group-title", "").split(";") if g.strip()]
    tematica = next((CATEGORIAS[g] for g in grupos if g in CATEGORIAS), None)
    if "geo-blocked" in c["nombre"].lower() or estado == "geo":
        return f"Solo desde {cfg['pais']}"
    if base in NOTICIAS_NOMBRES:
        return "Noticias"
    if base in nac_pos or base.startswith("tve internacional"):
        return tematica if tematica in TEMATICAS else "Generalistas"
    if base.startswith("pluto tv") or "x pluto" in base:
        return tematica or "Cine y series"
    if any(re.search(r"\b" + re.escape(p.strip()) + r"\b", base) for p in cfg["regional"]):
        return cfg["locales"]
    if tematica:
        return tematica
    if "general" in grupos or LOCAL.search(base):
        return cfg["locales"]
    return "Otros"


# ---------------------------------------------------------------- proceso

def organizar(cfg):
    canales = []
    for url in cfg["fuentes"]:
        canales += parsear(leer(url))
    con_drm = [c for c in canales if "drm-blocked" in c["nombre"].lower()]
    excluidos = sum(1 for c in canales if pirata(c))
    canales = [c for c in canales if not pirata(c) and "drm-blocked" not in c["nombre"].lower()]
    with cf.ThreadPoolExecutor(max_workers=48) as ex:
        estados = list(ex.map(comprobar, canales))

    nac_pos = {n: i for i, n in enumerate(cfg.get("nacionales", []))}
    orden = orden_categorias(cfg)
    por_pais = cfg.get("agrupar") == "pais"
    resumen = {"total": len(canales) + excluidos + len(con_drm), "excluidos_de_pago": excluidos,
               "con_drm": len(con_drm), "muertos": 0,
               "repetidos": 0, "por_categoria": {}}
    elegidos = {}
    for c, est in zip(canales, estados):
        if est == "muerto":
            resumen["muertos"] += 1
            continue
        c["estado"] = est
        c["categoria"] = categoria(c, est, cfg, nac_pos)
        k = (c["categoria"] + "|" if por_pais else "") + (clave(c["nombre"]) or c["url"])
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
    if por_pais:
        # Países con muy pocos canales → "Otros países" (para no tener 60 categorías de 1 canal).
        cuenta = {}
        for c in finales:
            cuenta[c["categoria"]] = cuenta.get(c["categoria"], 0) + 1
        fijos = set(cfg.get("primero", [])) | {"Internacional"}
        for c in finales:
            cat = c["categoria"]
            if cat not in fijos and not cat.startswith("Pueden no verse") and cuenta[cat] < 3:
                c["categoria"] = "Otros países"
    if por_pais:
        primero = cfg.get("primero", [])
        def pos(cat):
            if cat in primero:
                return (0, primero.index(cat), "")
            if cat == "Internacional":
                return (2, 0, "")
            if cat == "Otros países":
                return (2, 1, "")
            if cat.startswith("Pueden no verse"):
                return (3, 0, "")
            return (1, 0, sin_acentos(cat))
        finales.sort(key=lambda c: (pos(c["categoria"]), sin_acentos(clave(c["nombre"]))))
    else:
        finales.sort(key=lambda c: (orden.index(c["categoria"]), nac_pos.get(clave(c["nombre"]), 999),
                                    sin_acentos(clave(c["nombre"]))))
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
    for cfg in PAISES + TEMATICAS_MUNDO:
        try:
            texto, resumen = organizar(cfg)
        except Exception as e:  # si una fuente falla, las demás siguen
            print(cfg["pais"], "ERROR", e)
            continue
        with open(os.path.join(salida, cfg["archivo"]), "w", encoding="utf-8") as f:
            f.write(texto)
        informe[cfg["pais"]] = resumen
        print(cfg["pais"], json.dumps(resumen, ensure_ascii=False))
    with open(os.path.join(salida, "resumen.json"), "w", encoding="utf-8") as f:
        json.dump(informe, f, ensure_ascii=False, indent=2)
    with open(os.path.join(salida, "README.md"), "w", encoding="utf-8") as f:
        f.write("# Listas organizadas de Rocket TV\n\nSe rehacen solas cada día. Ver resumen.json.\n")


if __name__ == "__main__":
    main()
