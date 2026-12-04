#!/usr/bin/env python3
"""Resumen de una o varias listas m3u (categorías, nombres y servidores), sin mostrar enlaces."""
import collections, re, sys, urllib.parse, urllib.request

UA = "VLC/3.0.20 LibVLC/3.0.20"

for url in sys.argv[1:]:
    print("=" * 70)
    print("LISTA:", url)
    try:
        req = urllib.request.Request(url, headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            print("Dirección final:", r.geturl().split("?")[0])
    except Exception as e:
        print("ERROR al descargar:", e)
        continue
    text = raw.decode("utf-8", "replace")
    nombres, grupos, hosts = [], collections.Counter(), collections.Counter()
    pendiente = None
    for linea in text.splitlines():
        linea = linea.strip()
        if linea.startswith("#EXTINF"):
            g = re.search(r'group-title="([^"]*)"', linea)
            coma = linea.find(",", linea.rfind('"') if '"' in linea else 0)
            pendiente = (linea[coma + 1:].strip() if coma >= 0 else "", g.group(1) if g else "(sin categoría)")
        elif linea and not linea.startswith("#") and pendiente:
            nombres.append(pendiente)
            grupos[pendiente[1]] += 1
            h = urllib.parse.urlparse(linea).hostname or "?"
            if re.fullmatch(r"[\d.]+", h):
                h = "(IP directa)"
            hosts[h] += 1
            pendiente = None
    print("Canales:", len(nombres))
    print("Categorías:")
    for g, n in grupos.most_common():
        print(f"  {n:4d}  {g}")
    print("Servidores (dominios):")
    for h, n in hosts.most_common(25):
        print(f"  {n:4d}  {h}")
    print("Canales por categoría:")
    for g, _ in grupos.most_common():
        print(f"  [{g}] " + " | ".join(n for n, gg in nombres if gg == g)[:1500])
