#!/usr/bin/env python3
"""Servidor Stratum v1 falso para probar el minero sin un pool real (solo biblioteca estandar).

Uso:
    python tools/mock_stratum.py                  # escucha en 0.0.0.0:3333, dificultad 0.0001
    python tools/mock_stratum.py --selfcheck      # comprueba su propio codigo de hash y sale
    python tools/mock_stratum.py --diff 0.001 --new-job-every 30 --clean-every 3

Para el telefono: `adb reverse tcp:3333 tcp:3333` y poner host 127.0.0.1 puerto 3333 en Ajustes,
(o la IP del PC en la LAN). Dirección: cualquiera valida (el mock no la comprueba).

Cada share recibido se valida recalculando SHA256d de la cabecera a partir de coinbase+merkle y se
registra como ACCEPT / REJECT, con el hash y la dificultad alcanzada.
"""
import argparse
import asyncio
import hashlib
import json
import os
import struct
import sys
import time

DIFF1_TARGET = 0xFFFF << 208


def sha256d(b: bytes) -> bytes:
    return hashlib.sha256(hashlib.sha256(b).digest()).digest()


def swap_words(b: bytes) -> bytes:
    """Invierte cada palabra de 4 bytes (prevhash Stratum <-> orden de cabecera). Es una involucion."""
    assert len(b) % 4 == 0
    return b"".join(b[i:i + 4][::-1] for i in range(0, len(b), 4))


def share_target(diff: float) -> int:
    # floor(diff1 / diff) con precision de 1e-12 en la dificultad (sin flotantes de 53 bits sobre 2^224).
    scale = 10 ** 12
    return (DIFF1_TARGET * scale) // int(round(diff * scale))


class Job:
    def __init__(self, job_id: str, en1: bytes, en2_size: int, clean: bool):
        self.job_id = job_id
        self.clean = clean
        self.prev_header = os.urandom(32)  # bytes de cabecera (orden interno)
        self.prevhash_stratum = swap_words(self.prev_header)
        self.version = 0x20000000
        self.nbits = 0x1D00FFFF
        self.ntime = int(time.time())
        self.branch = [os.urandom(32), os.urandom(32)]
        height = 840000 + int(time.time()) % 1000
        script_len = 4 + len(en1) + en2_size  # height push (4) + extranonce1 + extranonce2
        self.coinb1 = (
            struct.pack("<I", 1)  # version
            + b"\x01"  # 1 entrada
            + b"\x00" * 32 + b"\xff\xff\xff\xff"  # outpoint nulo
            + bytes([script_len])
            + b"\x03" + struct.pack("<I", height)[:3]  # push de 3 bytes: altura
        )
        self.coinb2 = (
            b"\xff\xff\xff\xff"  # sequence
            + b"\x01"  # 1 salida
            + struct.pack("<Q", 312500000)
            + b"\x19\x76\xa9\x14" + b"\x11" * 20 + b"\x88\xac"  # P2PKH de relleno
            + b"\x00\x00\x00\x00"  # locktime
        )

    def merkle_root(self, en1: bytes, en2: bytes) -> bytes:
        h = sha256d(self.coinb1 + en1 + en2 + self.coinb2)
        for b in self.branch:
            h = sha256d(h + b)
        return h

    def header(self, en1: bytes, en2: bytes, ntime: int, nonce_le4: bytes) -> bytes:
        return (
            struct.pack("<I", self.version)
            + self.prev_header
            + self.merkle_root(en1, en2)
            + struct.pack("<I", ntime)
            + struct.pack("<I", self.nbits)
            + nonce_le4
        )

    def notify_params(self, ntime_override=None):
        ntime = self.ntime if ntime_override is None else ntime_override
        return [
            self.job_id,
            self.prevhash_stratum.hex(),
            self.coinb1.hex(),
            self.coinb2.hex(),
            [b.hex() for b in self.branch],
            "%08x" % self.version,
            "%08x" % self.nbits,
            "%08x" % ntime,
            self.clean,
        ]


def check_share(job: Job, en1: bytes, en2_size: int, en2_hex: str, ntime_hex: str, nonce_hex: str, diff: float):
    """Devuelve (ok, motivo, hash_hex_display, dificultad_alcanzada)."""
    if len(en2_hex) != en2_size * 2 or len(ntime_hex) != 8 or len(nonce_hex) != 8:
        return False, "malformed", "", 0.0
    try:
        en2 = bytes.fromhex(en2_hex)
        ntime = int(ntime_hex, 16)
        nonce_le = bytes.fromhex(nonce_hex)[::-1]  # el nonce llega como numero hex big-endian
    except ValueError:
        return False, "malformed", "", 0.0
    h = sha256d(job.header(en1, en2, ntime, nonce_le))
    value = int.from_bytes(h, "little")
    achieved = DIFF1_TARGET / value if value else float("inf")
    disp = h[::-1].hex()
    if value > share_target(diff):
        return False, "Low difficulty share", disp, achieved
    return True, None, disp, achieved


class Session:
    def __init__(self, server, reader, writer):
        self.server = server
        self.reader = reader
        self.writer = writer
        self.peer = writer.get_extra_info("peername")
        self.en1 = os.urandom(4)
        self.en2_size = 4
        self.seen = set()
        self.accepted = 0
        self.rejected = 0

    def send(self, obj):
        self.writer.write((json.dumps(obj) + "\n").encode())

    def log(self, msg):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)

    async def run(self):
        self.log("conexion de %s" % (self.peer,))
        self.server.sessions.add(self)
        try:
            while True:
                line = await self.reader.readline()
                if not line:
                    break
                try:
                    msg = json.loads(line)
                except ValueError:
                    continue
                await self.handle(msg)
                await self.writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            self.server.sessions.discard(self)
            self.log("cerrada %s (aceptados=%d rechazados=%d)" % (self.peer, self.accepted, self.rejected))
            self.writer.close()

    async def handle(self, msg):
        mid, method, params = msg.get("id"), msg.get("method"), msg.get("params") or []
        if method == "mining.subscribe":
            self.send({"id": mid, "result": [[["mining.notify", "mock-sub-1"]], self.en1.hex(), self.en2_size], "error": None})
        elif method == "mining.authorize":
            self.log("authorize %s" % (params[0] if params else "?"))
            self.send({"id": mid, "result": True, "error": None})
            self.send({"id": None, "method": "mining.set_difficulty", "params": [self.server.diff]})
            self.send_job(self.server.current_job)
        elif method == "mining.submit":
            self.on_submit(mid, params)
        else:
            self.send({"id": mid, "result": None, "error": [20, "Unknown method", None]})

    def send_job(self, job: Job):
        self.send({"id": None, "method": "mining.notify", "params": job.notify_params()})

    def on_submit(self, mid, params):
        if len(params) < 5:
            self.send({"id": mid, "result": False, "error": [20, "Malformed", None]})
            return
        _user, job_id, en2_hex, ntime_hex, nonce_hex = params[:5]
        job = self.server.jobs.get(job_id)
        if job is None:
            self.rejected += 1
            self.log("REJECT job desconocido/caducado %s" % job_id)
            self.send({"id": mid, "result": False, "error": [21, "Job not found", None]})
            return
        dup = (job_id, en2_hex, ntime_hex, nonce_hex)
        if dup in self.seen:
            self.rejected += 1
            self.log("REJECT duplicado %s" % (dup,))
            self.send({"id": mid, "result": False, "error": [22, "Duplicate share", None]})
            return
        self.seen.add(dup)
        ok, reason, disp, achieved = check_share(job, self.en1, self.en2_size, en2_hex, ntime_hex, nonce_hex, self.server.diff)
        if ok:
            self.accepted += 1
            self.log("ACCEPT job=%s en2=%s nonce=%s hash=%s diff=%.6g" % (job_id, en2_hex, nonce_hex, disp, achieved))
            self.send({"id": mid, "result": True, "error": None})
        else:
            self.rejected += 1
            self.log("REJECT (%s) job=%s en2=%s nonce=%s hash=%s diff=%.6g" % (reason, job_id, en2_hex, nonce_hex, disp, achieved))
            self.send({"id": mid, "result": False, "error": [23, reason, None]})


class Server:
    def __init__(self, diff, new_job_every, clean_every):
        self.diff = diff
        self.new_job_every = new_job_every
        self.clean_every = clean_every
        self.sessions = set()
        self.jobs = {}
        self.counter = 0
        self.current_job = self.make_job(True)

    def make_job(self, clean):
        self.counter += 1
        job = Job("job%04d" % self.counter, b"\x00" * 4, 4, clean)  # solo importa la longitud de en1 (4); el en1 real es por sesion
        self.jobs[job.job_id] = job
        for old in list(self.jobs)[:-8]:  # conserva los ultimos 8
            del self.jobs[old]
        return job

    async def job_loop(self):
        if self.new_job_every <= 0:
            return
        n = 0
        while True:
            await asyncio.sleep(self.new_job_every)
            n += 1
            clean = self.clean_every > 0 and n % self.clean_every == 0
            self.current_job = self.make_job(clean)
            print("[%s] nuevo trabajo %s clean=%s" % (time.strftime("%H:%M:%S"), self.current_job.job_id, clean), flush=True)
            for s in list(self.sessions):
                try:
                    s.send_job(self.current_job)
                    await s.writer.drain()
                except ConnectionError:
                    pass


def selfcheck() -> int:
    ok = True

    # 1) SHA256d: cabecera del bloque genesis.
    merkle_display = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    header = (
        struct.pack("<I", 1) + b"\x00" * 32 + bytes.fromhex(merkle_display)[::-1]
        + struct.pack("<I", 1231006505) + struct.pack("<I", 0x1D00FFFF) + struct.pack("<I", 2083236893)
    )
    got = sha256d(header)[::-1].hex()
    want = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
    print("genesis hash:", "OK" if got == want else "FALLO (%s)" % got)
    ok &= got == want

    # 2) swap_words es involucion y el prevhash cumple el convenio del cliente (invierte cada palabra).
    x = bytes(range(32))
    ok &= swap_words(swap_words(x)) == x and swap_words(x)[:4] == bytes([3, 2, 1, 0])
    print("prevhash word swap: OK" if swap_words(swap_words(x)) == x else "prevhash: FALLO")

    # 3) Camino completo: minar un share con dificultad muy baja y validarlo con check_share.
    diff = 0.00005
    job = Job("selfcheck", b"\x01\x02\x03\x04", 4, True)
    en1, en2 = b"\x01\x02\x03\x04", (7).to_bytes(4, "little")
    ntime = job.ntime
    prefix = job.header(en1, en2, ntime, b"")
    found = None
    for nonce in range(5_000_000):
        h = sha256d(prefix + struct.pack("<I", nonce))
        if int.from_bytes(h, "little") <= share_target(diff):
            found = nonce
            break
    if found is None:
        print("no se encontro nonce (inesperado)")
        return 1
    res = check_share(job, en1, 4, en2.hex(), "%08x" % ntime, "%08x" % found, diff)
    print("share minado nonce=%d -> %s diff=%.5g" % (found, "ACCEPT" if res[0] else "REJECT", res[3]))
    ok &= res[0]
    # Un nonce que (casi seguro) no cumple debe rechazarse; se busca uno explicito.
    for bad in range(found + 1, found + 100000):
        if int.from_bytes(sha256d(prefix + struct.pack("<I", bad)), "little") > share_target(diff):
            res2 = check_share(job, en1, 4, en2.hex(), "%08x" % ntime, "%08x" % bad, diff)
            print("share invalido ->", "REJECT (correcto)" if not res2[0] else "ACCEPT (FALLO)")
            ok &= not res2[0]
            break
    # Orden del nonce en el texto: numero hex big-endian (convenio de JobBuilder.nonceToHex).
    ok &= check_share(job, en1, 4, en2.hex(), "%08x" % ntime, "%08x" % found, diff)[0]
    print("SELFCHECK", "OK" if ok else "FALLO")
    return 0 if ok else 1


async def amain(args):
    srv = Server(args.diff, args.new_job_every, args.clean_every)

    async def on_conn(reader, writer):
        s = Session(srv, reader, writer)
        await s.run()

    server = await asyncio.start_server(on_conn, args.host, args.port)
    print("mock stratum en %s:%d  dificultad=%g  nuevo trabajo cada %ss" % (args.host, args.port, args.diff, args.new_job_every), flush=True)
    asyncio.create_task(srv.job_loop())
    async with server:
        await server.serve_forever()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=3333)
    ap.add_argument("--diff", type=float, default=0.0001, help="dificultad de share (por defecto 0.0001)")
    ap.add_argument("--new-job-every", type=float, default=30.0, help="segundos entre trabajos nuevos (0 = nunca)")
    ap.add_argument("--clean-every", type=int, default=3, help="cada N trabajos nuevos marca clean_jobs (0 = nunca)")
    ap.add_argument("--selfcheck", action="store_true")
    args = ap.parse_args()
    if args.selfcheck:
        sys.exit(selfcheck())
    try:
        asyncio.run(amain(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
