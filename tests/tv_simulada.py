#!/usr/bin/env python3
"""TV DLNA simulada en 127.0.0.1: comprueba lo que EnviaTV envía de verdad.

Uso: tv_simulada.py <ejecutable EnviaTV> <carpeta temporal>
"""
import hashlib, os, re, socket, subprocess, sys, threading, urllib.error, urllib.request
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

exe, tmp = sys.argv[1], sys.argv[2]
video = os.path.join(tmp, "Película & prueba.mkv")
subs = os.path.join(tmp, "prueba.srt")
content = os.urandom(5_000_003)
open(video, "wb").write(content)
open(subs, "w", encoding="utf-8").write("1\n00:00:01,000 --> 00:00:02,000\n¡Hola!\n")

actions, checks, state = [], [], {"value": "STOPPED", "plays": 0}
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def check(name, ok):
    checks.append((name, bool(ok)))


def fetch(url, method="GET", **headers):
    request = urllib.request.Request(url, method=method, headers=headers)
    try:
        with opener.open(request, timeout=10) as r:
            return r.status, r.headers, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read()


def inspect(uri, metadata):
    root = ET.fromstring(metadata)
    check("titulo con acentos y &", any(e.text == "Película & prueba" for e in root.iter()))
    check("mime anunciado por la TV", "http-get:*:video/x-mkv:" in metadata)
    status, h, body = fetch(uri)
    check("video completo", status == 200 and hashlib.sha256(body).digest() == hashlib.sha256(content).digest())
    status, h, body = fetch(uri, Range="bytes=1000-1999")
    check("rango intermedio", status == 206 and body == content[1000:2000]
          and h["Content-Range"] == f"bytes 1000-1999/{len(content)}")
    status, h, body = fetch(uri, Range="bytes=5000000-")
    check("rango final abierto", status == 206 and body == content[5000000:])
    status, h, body = fetch(uri, Range="bytes=-10")
    check("ultimos bytes", status == 206 and body == content[-10:])
    check("rango invalido", fetch(uri, Range="bytes=9000000-")[0] == 416)
    status, h, body = fetch(uri, "HEAD", **{"getCaptionInfo.sec": "1"})
    check("HEAD con tamano", status == 200 and h["Content-Length"] == str(len(content)) and body == b"")
    check("cabeceras DLNA", "DLNA.ORG_OP=01" in (h["contentFeatures.dlna.org"] or ""))
    caption = h["CaptionInfo.sec"]
    check("subtitulos", caption and "¡Hola!" in fetch(caption)[2].decode("utf-8"))
    base = uri.split("/", 3)
    check("otros archivos inaccesibles", fetch("/".join(base[:3]) + "/../../etc/hosts")[0] == 404)


class TV(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, code, text):
        data = text.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/xml; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        services = "".join(
            f"<service><serviceType>urn:schemas-upnp-org:service:{s}:1</serviceType><controlURL>/c/{s}</controlURL></service>"
            for s in ("RenderingControl", "ConnectionManager", "AVTransport"))
        self.reply(200, '<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>'
                        "<friendlyName>TV simulada</friendlyName><manufacturer>Samsung</manufacturer>"
                        f"<modelName>UN55F7500</modelName><UDN>uuid:1</UDN><serviceList>{services}</serviceList></device></root>")

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"])).decode()
        action = self.headers["SOAPACTION"].strip('"').split("#")[1]
        actions.append(action)
        args = {e.tag: e.text for e in ET.fromstring(body).iter()}
        out = {}
        if action == "SetAVTransportURI":
            inspect(args["CurrentURI"], args["CurrentURIMetaData"])
        elif action == "Play":
            state["plays"] += 1
            if state["plays"] == 1:  # como una TV real que aún está cargando
                return self.reply(500, "<e><errorCode>701</errorCode><errorDescription>Transition not available</errorDescription></e>")
            state["value"] = "PLAYING"
        elif action == "Pause":
            state["value"] = "PAUSED_PLAYBACK"
        elif action == "Stop":
            state["value"] = "STOPPED"
        elif action == "Seek":
            check("formato de avance", args.get("Target") == "00:01:05" and args.get("Unit") == "REL_TIME")
        elif action == "GetTransportInfo":
            out = {"CurrentTransportState": state["value"]}
        elif action == "GetPositionInfo":
            out = {"RelTime": "0:00:03", "TrackDuration": "1:30:00"}
        elif action == "GetVolume":
            out = {"CurrentVolume": "12"}
        elif action == "SetVolume":
            check("volumen", args.get("DesiredVolume") == "12")
        elif action == "GetProtocolInfo":
            out = {"Source": "", "Sink": "http-get:*:video/mp4:*,http-get:*:video/x-mkv:*"}
        inner = "".join(f"<{k}>{v}</{k}>" for k, v in out.items())
        self.reply(200, '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                        f'<u:{action}Response xmlns:u="x">{inner}</u:{action}Response></s:Body></s:Envelope>')


http = ThreadingHTTPServer(("127.0.0.1", 0), TV)
threading.Thread(target=http.serve_forever, daemon=True).start()
udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
udp.bind(("127.0.0.1", 1900))


def ssdp():
    while True:
        data, address = udp.recvfrom(4096)
        if data.startswith(b"M-SEARCH"):
            udp.sendto(f"HTTP/1.1 200 OK\r\nLOCATION: http://127.0.0.1:{http.server_port}/d.xml\r\n\r\n".encode(), address)


threading.Thread(target=ssdp, daemon=True).start()
result = subprocess.run([exe, "--probar", "127.0.0.1", video, subs], capture_output=True, text=True, timeout=45)
print(result.stdout, result.stderr)
check("la app termina bien", result.returncode == 0)
check("reintenta Play", state["plays"] == 2)
check("orden completa", all(a in actions for a in ("SetAVTransportURI", "Play", "Seek", "Pause", "SetVolume", "Stop")))
check("todas las comprobaciones", len(checks) >= 16)
for name, ok in checks:
    print("OK   " if ok else "FALLO", name)
sys.exit(0 if all(ok for _, ok in checks) else 1)
