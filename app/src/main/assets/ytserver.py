# Servidor do YouTube Favoritos: mantém o yt-dlp carregado entre vídeos.
# Recebe uma linha JSON por pedido {"n":1,"opts":[...],"url":"..."} e responde {"n":1,"code":0,"out":"...","err":"..."}.
# code 0 = ok, 1 = erro do yt-dlp (como o programa normal), 3 = falha do próprio servidor (o app usa o jeito antigo).
import sys, json, io

proto_in = sys.stdin
proto_out = sys.stdout


def emit(obj):
    proto_out.write(json.dumps(obj) + "\n")
    proto_out.flush()


class Cap(io.TextIOBase):
    encoding = "utf-8"
    errors = "replace"

    def __init__(self):
        self.parts = []

    def write(self, s):
        if isinstance(s, (bytes, bytearray)):
            s = s.decode("utf-8", "replace")
        self.parts.append(s)
        return len(s)

    def writable(self):
        return True

    def isatty(self):
        return False

    def take(self):
        s = "".join(self.parts)
        self.parts = []
        return s


def main():
    path = sys.argv[1]
    sys.path.insert(0, path)
    sys.argv = ["yt-dlp"]
    out_cap, err_cap = Cap(), Cap()
    sys.stdout, sys.stderr = out_cap, err_cap
    try:
        import yt_dlp
        from yt_dlp import YoutubeDL, parse_options
        from yt_dlp.utils import DownloadError
        try:
            import yt_dlp.extractor.youtube  # noqa: F401  (deixa o extrator do YouTube já carregado)
        except Exception:
            pass
        version = getattr(getattr(yt_dlp, "version", None), "__version__", "?")
    except BaseException as e:
        emit({"ready": 0, "err": err_cap.take() + repr(e)})
        return
    emit({"ready": 1, "v": version})
    cache = {}
    for line in proto_in:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        n = req.get("n")
        opts = req.get("opts")
        url = req.get("url")
        if opts is None or not url:
            emit({"n": n, "code": 0, "out": "", "err": ""})
            continue
        out_cap.take(); err_cap.take()
        key = "\0".join(opts)
        code = 0
        ydl = None
        try:
            ydl = cache.pop(key, None)
            if ydl is None:
                ydl = YoutubeDL(parse_options(list(opts) + [url])[3])
            # Cada vídeo começa como um visitante novo, como quando cada vídeo abria um Python novo:
            # cookies de uma busca não passam para a seguinte.
            try:
                ydl.cookiejar.clear()
            except Exception:
                pass
            ydl._download_retcode = 0
            code = 1 if ydl.download([url]) else 0
            cache[key] = ydl
            while len(cache) > 4:
                old = cache.pop(next(iter(cache)))
                try:
                    old.close()
                except Exception:
                    pass
        except DownloadError:
            code = 1
        except SystemExit as e:
            code = 1 if e.code else 0
            if e.code == 2:
                code = 3
        except BaseException as e:
            code = 3
            err_cap.write("\n" + repr(e))
        emit({"n": n, "code": code, "out": out_cap.take(), "err": err_cap.take()})


main()
