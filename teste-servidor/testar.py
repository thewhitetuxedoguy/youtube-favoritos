"""Testa o servidor do yt-dlp do app (app/src/main/assets/ytserver.py) sem Android e sem internet.

Uso: pip install --target pasta yt-dlp && python3 teste-servidor/testar.py pasta
"""
import functools, http.server, json, os, subprocess, sys, tempfile, threading

here = os.path.dirname(os.path.abspath(__file__))
server = os.path.join(here, "..", "app", "src", "main", "assets", "ytserver.py")
www = tempfile.mkdtemp()
with open(os.path.join(www, "a.mp4"), "wb") as f:
    f.write(os.urandom(100_000))


class Quiet(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *a):
        pass


web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Quiet, directory=www))
web.handle_error = lambda *a: None  # o yt-dlp fecha a conexão no meio do arquivo: normal
threading.Thread(target=web.serve_forever, daemon=True).start()
base = f"http://127.0.0.1:{web.server_port}/"

p = subprocess.Popen([sys.executable, "-I", server, os.path.abspath(sys.argv[1])], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
first = json.loads(p.stdout.readline())
assert first["ready"] == 1, first
print("yt-dlp", first["v"])
opts = ["--no-playlist", "--dump-json", "--socket-timeout", "15", "--proxy", ""]
# O servidor tem que continuar respondendo certo depois de um erro do yt-dlp (1) e de uma opção inválida (3).
for n, (o, name, want) in enumerate([(opts, "a.mp4", 0), (opts, "nao-existe.mp4", 1), (opts, "a.mp4", 0), (opts + ["--opcao-falsa"], "a.mp4", 3), (opts, "a.mp4", 0)]):
    p.stdin.write(json.dumps({"n": n, "opts": o, "url": base + name}) + "\n")
    p.stdin.flush()
    r = json.loads(p.stdout.readline())
    assert (r["n"], r["code"]) == (n, want), r
    if want == 0:
        assert json.loads(r["out"])["url"] == base + name, r
p.stdin.close()
assert p.wait(20) == 0
print("servidor ok")
