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
MENGE = re.compile(r'(\d+)[.,](\d)\s*MB\s*(?:von|of|/)\s*(\d+)[.,](\d)\s*MB')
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


def lies(name):
    """Menge per Texterkennung aus einem Bildschirmfoto"""
    text = subprocess.run(['tesseract', os.path.join(AUS, name + '.png'), '-', '--psm', '11'], capture_output=True, text=True).stdout
    return MENGE.search(text)


def bremse(kbit):
    """Leitung des Runners bremsen (die Bremse des Emulators lässt die ersten Megabyte ungebremst durch)"""
    netz = re.search(r'dev (\S+)', subprocess.run(['ip', 'route', 'show', 'default'], capture_output=True, text=True).stdout)[1]
    # eigener Filter (pref 7) an der Eingangsseite, die GitHub-Runner schon mitbringen; nur dieser wird wieder entfernt
    subprocess.run(['sudo', 'tc', 'filter', 'del', 'dev', netz, 'ingress', 'pref', '7'], capture_output=True)
    if kbit:
        subprocess.run(['sudo', 'tc', 'qdisc', 'add', 'dev', netz, 'clsact'], capture_output=True)  # „gibt es schon“ ist in Ordnung
        e = subprocess.run(['sudo', 'tc', *(f'filter add dev {netz} ingress pref 7 protocol ip u32 match u32 0 0 '
                            f'police rate {kbit}kbit burst 100k drop').split()], capture_output=True, text=True)
        print('Bremse:', e.stderr.strip() or f'{kbit} kbit/s an {netz}')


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
        xml = ui()
        bremse(TEMPO)
        merke('„Jetzt aktualisieren“ angetippt', tippe(xml, 'Jetzt aktualisieren|Update now|Frissítés most'))
        # Bildschirmfotos + Texterkennung: uiautomator liest nur ein ruhiges Bild, hier ändert sich die Zahl laufend
        for n in range(10):
            time.sleep(0.5)
            bild(f'update-2-ladebalken-{n}')
        bremse(None)
        staende = [m for m in (lies(f'update-2-ladebalken-{n}') for n in range(10)) if m]
        werte = [int(m[1]) * 10 + int(m[2]) for m in staende]
        merke('Megabyte neben dem Balken', werte, [m[0] for m in staende])
        merke('Anzeige zählt hoch', len(set(werte)) > 1 and werte == sorted(werte))
        xml = warte(r'Erlaubnis für Updates|Permission for updates|Engedély a frissítésekhez', 120)
        bild('update-3-geladen')
        merke('fertig geladen, Installation kann beginnen', xml)
finally:
    bremse(None)
absturz = [z for z in adb('logcat', '-d', '-b', 'crash').splitlines() if f'Process: {PAKET}' in z]
merke('ohne Absturz', not absturz, absturz[:2])
sys.exit(1 if fehler else 0)
