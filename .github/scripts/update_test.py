#!/usr/bin/env python3
"""Update-Anzeige (Lel 31.12.2026: „… neben dem Ladebalken auch angezeigt wird, wie viel Megabyte von wie viel …“).

Die Test-APK trägt die Version 0.1 und findet deshalb auf kinolel.de die veröffentlichte Version. Ablauf: Hinweis ->
„Jetzt aktualisieren“ -> Balken mit „12,3 MB von 31,6 MB“ (Netz gebremst) -> fertig geladen, Android-Erlaubnis wird erklärt.
Aufruf: python3 update_test.py <test-apk> <paket> <activity> <kbit/s> <ausgabe-ordner>   (Exit-Code 1 = Fehler)"""
import os
import re
import subprocess
import sys
import time

APK, PAKET, ACTIVITY, TEMPO, AUS = sys.argv[1:6]
os.makedirs(AUS, exist_ok=True)
MENGE = re.compile(r'(\d+)[.,](\d) MB (?:von|of|/) (\d+)[.,](\d) MB')
fehler = []


def adb(*a, zeit=60):
    try:
        return subprocess.run(['adb', *a], capture_output=True, text=True, timeout=zeit, errors='replace').stdout
    except subprocess.TimeoutExpired:
        return ''


def ui():
    return adb('exec-out', 'uiautomator', 'dump', '/dev/tty', zeit=30)


def texte(xml):
    return re.findall(r' text="([^"]+)"', xml)


def tippe(xml, muster):
    for text, l, o, r, u in re.findall(r' text="([^"]+)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        if re.fullmatch(muster, text, re.I):
            adb('shell', 'input', 'tap', str((int(l) + int(r)) // 2), str((int(o) + int(u)) // 2))
            return True
    return False


def bild(name):
    with open(os.path.join(AUS, name + '.png'), 'wb') as f:
        f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True).stdout)


def merke(name, ok, info=''):
    print('UPDATE:', name, 'OK' if ok else 'FEHLT', info, flush=True)
    if not ok:
        fehler.append(name)
    return ok


def warte(muster, frist, takt=1.5):
    """Oberfläche lesen, bis ein Text passt; fremde „reagiert nicht“-Meldungen wegtippen"""
    ende, xml = time.time() + frist, ''
    while time.time() < ende:
        xml = ui()
        if any(re.search(muster, t) for t in texte(xml)):
            return xml
        if re.search(r"isn't responding|reagiert nicht", xml):
            tippe(xml, 'Wait|Warten')
        time.sleep(takt)
    print('zuletzt sichtbar:', texte(xml)[:8])
    return None


adb('shell', 'settings', 'put', 'global', 'hide_error_dialogs', '1')
print(adb('install', '-r', APK, zeit=180).strip())
adb('shell', 'pm', 'grant', PAKET, 'android.permission.POST_NOTIFICATIONS')
adb('shell', 'am', 'start', '-W', '-n', f'{PAKET}/{ACTIVITY}')
try:
    xml = warte(r'Update verfügbar|Update available|Frissítés elérhető', 90)
    bild('update-1-hinweis')
    if merke('Hinweis auf neue Version', xml):
        time.sleep(8)  # die Seite dahinter soll fertig sein, bevor das Netz gebremst wird
        for b in (('speed', f'{TEMPO}:{TEMPO}'), ('delay', 'none')):
            adb('emu', 'network', *b)
        merke('„Jetzt aktualisieren“ angetippt', tippe(ui(), 'Jetzt aktualisieren|Update now|Frissítés most'))
        # Langsam genug, dass sich die Zahl nur etwa alle 2 s ändert: uiautomator liest nur ein ruhiges Bild
        time.sleep(4)
        bild('update-2-ladebalken')
        staende, ende = [], time.time() + 45
        while time.time() < ende and len(set(staende)) < 3:
            staende += [m[0] for m in map(MENGE.fullmatch, texte(ui())) if m]
        werte = [int(m[1]) * 10 + int(m[2]) for m in map(MENGE.fullmatch, staende)]
        merke('Megabyte neben dem Balken', werte, staende)
        merke('Anzeige zählt hoch', len(set(werte)) > 1 and werte == sorted(werte))
        adb('emu', 'network', 'speed', 'full')
        xml = warte(r'Erlaubnis für Updates|Permission for updates|Engedély a frissítésekhez', 120)
        bild('update-3-geladen')
        merke('fertig geladen, Installation kann beginnen', xml)
finally:
    adb('emu', 'network', 'speed', 'full')
absturz = [z for z in adb('logcat', '-d', '-b', 'crash').splitlines() if f'Process: {PAKET}' in z]
merke('ohne Absturz', not absturz, absturz[:2])
sys.exit(1 if fehler else 0)
