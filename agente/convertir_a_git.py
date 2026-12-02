#!/usr/bin/env python3
"""Convierte los bots de esta Pi en clones de su repo de GitHub, para actualizarlos con `git pull`
(o con el botón Actualizar del Pi Monitor) sin perder datos ni configuración.

Uso (en cada Pi, como tu usuario, NO con sudo; pedirá la contraseña al reiniciar servicios):
    python3 convertir_a_git.py              # simulacro: enseña qué haría con cada bot
    python3 convertir_a_git.py --aplicar    # lo hace
    python3 convertir_a_git.py --aplicar --solo wallabot.service

Por cada bot enlazado en el Pi Monitor:
  1. Mira si su carpeta ya es un clon de git (entonces no toca nada).
  2. Descarga su repo y averigua qué carpeta del repo corresponde a la del bot.
  3a. Si la carpeta coincide (p. ej. ~/wallabot ↔ repo wallabot): la convierte AHÍ MISMO.
  3b. Si no (p. ej. ~/wallapop-servidor-v0.1.56 ↔ repo/servidor): clona el repo en ~/<repo>,
      copia los datos (todo lo que no es del repo: config, bases de datos, sesiones, venv…)
      y cambia el servicio para que arranque desde la carpeta nueva. La vieja se queda como copia.
  4. Los archivos del repo que en la Pi eran distintos se dejan como en GitHub, con copia antes.
  5. Reinicia el bot y comprueba que arranca (y que vuelve a escuchar en su puerto).
     Si no, deshace los cambios de ese bot y sigue con el siguiente.

Repos privados: guarda antes un token de GitHub (solo lectura) con
    git config --global credential.helper store
y haz un `git clone` de cualquier repo privado: pedirá usuario y token una vez y lo recordará.
"""
import argparse
import datetime as dt
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time

OWNER = "svaronam"
# servicio -> repo de GitHub
REPOS = {
    "wallapop.service": "wallapop-republicar",
    "wallabot.service": "wallabot",
    "spotisync.service": "spotisync-app",
    "jobradar.service": "Jobradar",
    "diecast-radar.service": "diecast-radar",
    "oporadar.service": "oporadar",
    "opotest.service": "opotest",
    "opotest-ocr.service": "opotest",
    "recetabot.service": "recetabot",
    "insta-bot.service": "panel",
    "gsialerta.service": "gsi-alerta",
    "gasoradar.service": "GasoRadar",
    "habitaradar.service": "HabitaRadar",
    "garaje64.service": "Garaje64",
    "pararadar.service": "paroradar",  # repo renombrado (antes pararadar)
    "paroradar.service": "paroradar",
}
PI_AGENT_CFG = "/etc/pi-agent/config.json"
HOME = os.path.expanduser("~")
COPIAS = os.path.join(HOME, "copias-convertir-git")


def sh(cmd, timeout=120, cwd=None, check=False):
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, cwd=cwd)
    if check and r.returncode != 0:
        raise RuntimeError((r.stderr or r.stdout).strip()[-400:])
    return r.returncode, r.stdout, r.stderr


def git(wd, *args, timeout=180, check=False):
    return sh(["git", "-C", wd, *args], timeout=timeout, check=check)


def props(unit):
    _, out, _ = sh(["systemctl", "show", unit, "-p",
                    "WorkingDirectory,ExecStart,FragmentPath,ActiveState,LoadState,TriggeredBy"])
    d = {}
    for line in out.splitlines():
        k, _, v = line.partition("=")
        d[k] = v
    return d


def carpeta(p):
    wd = p.get("WorkingDirectory", "").lstrip("!-")
    if wd and os.path.isdir(wd):
        return wd
    m = re.search(r"argv\[\]=\S+ (/\S+\.py)", p.get("ExecStart", ""))
    return os.path.dirname(m.group(1)) if m else None


def puertos(unit):
    _, out, _ = sh(["ss", "-Hltnp"])
    res = set()
    for line in out.splitlines():
        for pid in re.findall(r"pid=(\d+)", line):
            try:
                if f"/{unit}" in open(f"/proc/{pid}/cgroup").read():
                    res.add(line.split()[3].rpartition(":")[2])
            except OSError:
                pass
    return res


def bots_enlazados():
    try:
        return [b["unit"] for b in json.load(open(PI_AGENT_CFG)).get("bots", [])]
    except (OSError, ValueError):
        return [u for u in REPOS if props(u).get("LoadState") == "loaded"]


def clonar(repo, destino):
    url = f"https://github.com/{OWNER}/{repo}.git"
    code, out, err = sh(["git", "clone", "--quiet", url, destino], timeout=600)
    if code != 0:
        if "Authentication" in err or "could not read Username" in err or "not found" in err.lower():
            raise RuntimeError(f"no puedo descargar {OWNER}/{repo}: si es privado, guarda antes el token (mira la ayuda del script)")
        raise RuntimeError(err.strip()[-300:])


def archivos_repo(raiz):
    _, out, _ = git(raiz, "ls-files")
    return [f for f in out.splitlines() if f]


def encajar(wd, tmp, ficheros):
    """Qué carpeta del repo es la del bot: la que más archivos tiene en común con ella."""
    dirs = {""}
    for f in ficheros:
        partes = f.split("/")[:-1]
        for i in range(1, len(partes) + 1):
            dirs.add("/".join(partes[:i]) + "/")
    mejor = ("", 0)
    for d in dirs:
        sub = [f[len(d):] for f in ficheros if f.startswith(d)]
        n = sum(1 for f in sub if os.path.isfile(os.path.join(wd, f)))
        # a igualdad de coincidencias, mejor la carpeta más concreta
        if n > mejor[1] or (n == mejor[1] and n and len(d) > len(mejor[0])):
            mejor = (d, n)
    return mejor


def iguales(a, b):
    try:
        with open(a, "rb") as fa, open(b, "rb") as fb:
            return fa.read() == fb.read()
    except OSError:
        return False


def instalar_deps(unit, codigo, viejo, si_falta=True):
    """Si el requirements*.txt del repo es distinto del que tenía el bot, lo instala en su venv."""
    ex = props(unit).get("ExecStart", "")
    venv = next((v for v in re.findall(r"(/[^\s;]+)/bin/[^\s;/]+", ex) if os.path.isfile(os.path.join(v, "pyvenv.cfg"))), None)
    if not venv:
        return
    for f in sorted(os.listdir(codigo)):
        antes = os.path.join(viejo, f)
        if not os.path.exists(antes) and not si_falta:
            continue  # en la conversión en su sitio, solo se guardó copia de lo que cambiaba
        if re.match(r"requirements[^/]*\.txt$", f) and not iguales(os.path.join(codigo, f), antes):
            print(f"    instalando dependencias nuevas ({f})…")
            code, out, err = sh([os.path.join(venv, "bin", "pip"), "install", "-q", "-r", os.path.join(codigo, f)], timeout=1800)
            if code != 0:
                print("    ⚠ pip falló: " + (err or out).strip()[-300:])


def espera_activo(unit, puertos_antes, segundos=240):  # hay bots que tardan en arrancar en una Pi 3
    fin = time.time() + segundos
    while time.time() < fin:
        p = props(unit)
        if p.get("ActiveState") == "failed":
            return False  # se ha caído: no hace falta esperar más
        if p.get("ActiveState") == "active" and (not puertos_antes or puertos_antes & puertos(unit)):
            time.sleep(3)
            if props(unit).get("ActiveState") == "active":
                return True
        time.sleep(3)
    # los bots que van con temporizador pueden quedar "inactive" tras ejecutarse bien
    return props(unit).get("ActiveState") in ("active", "inactive") and not puertos_antes


def planificar(unit):
    repo = REPOS.get(unit)
    p = props(unit)
    wd = carpeta(p)
    plan = {"unit": unit, "repo": repo, "wd": wd, "props": p}
    if not repo:
        return {**plan, "accion": "saltar", "motivo": "no sé cuál es su repo (añádelo a REPOS)"}
    if not wd:
        return {**plan, "accion": "saltar", "motivo": "no encuentro su carpeta"}
    code, out, _ = git(wd, "rev-parse", "--show-toplevel")
    if code == 0:
        _, url, _ = git(wd, "remote", "get-url", "origin")
        return {**plan, "accion": "ya", "motivo": f"ya es un clon ({url.strip() or 'sin remoto'})"}
    tmp = tempfile.mkdtemp(prefix="conv-")
    try:
        clonar(repo, os.path.join(tmp, "r"))
    except RuntimeError as e:
        shutil.rmtree(tmp, ignore_errors=True)
        return {**plan, "accion": "saltar", "motivo": str(e)}
    raiz_tmp = os.path.join(tmp, "r")
    fich = archivos_repo(raiz_tmp)
    sub, n = encajar(wd, raiz_tmp, fich)
    if n < 2:
        shutil.rmtree(tmp, ignore_errors=True)
        return {**plan, "accion": "saltar", "motivo": "su carpeta no se parece al repo; revísalo a mano"}
    plan.update(tmp=tmp, sub=sub, coinciden=n, distintos=[], faltan=[])
    if not sub or wd.rstrip("/").endswith("/" + sub.rstrip("/")):
        raiz = wd if not sub else wd.rstrip("/")[: -len(sub.rstrip("/"))].rstrip("/")
        if os.path.realpath(raiz) in (os.path.realpath(HOME), "/", "/home"):
            shutil.rmtree(tmp, ignore_errors=True)
            return {**plan, "accion": "saltar", "motivo": f"tendría que convertir {raiz} entera; revísalo a mano"}
        # en la raíz se compara el repo entero: lo distinto se sobrescribe (con copia) y lo que falta se crea
        plan.update(accion="aqui", raiz=raiz,
                    distintos=[f for f in fich if os.path.isfile(os.path.join(raiz, f))
                               and not iguales(os.path.join(raiz, f), os.path.join(raiz_tmp, f))],
                    faltan=[f for f in fich if not os.path.lexists(os.path.join(raiz, f))])
    else:
        nueva = os.path.join(HOME, repo)
        misma = os.path.exists(nueva) and os.path.realpath(nueva) == os.path.realpath(wd)
        if os.path.exists(nueva) and not misma:
            return {**plan, "accion": "saltar", "motivo": f"tendría que moverlo a {nueva}, pero ya existe esa carpeta"}
        sub_files = [f[len(sub):] for f in fich if f.startswith(sub)]
        plan.update(accion="mover", raiz=nueva, wd_nuevo=os.path.join(nueva, sub).rstrip("/"), misma=misma,
                    distintos=[sub + f for f in sub_files if os.path.isfile(os.path.join(wd, f))
                               and not iguales(os.path.join(wd, f), os.path.join(raiz_tmp, sub, f))])
    # ¿algún archivo distinto parece más nuevo en la Pi que en GitHub? (cambios que nunca se subieron)
    base = plan["raiz"] if plan["accion"] == "aqui" else wd
    nuevos_pi = []
    for f in plan["distintos"]:
        local = os.path.join(base, f if plan["accion"] == "aqui" else f[len(sub):])
        _, ct, _ = git(raiz_tmp, "log", "-1", "--format=%ct", "--", f)
        if ct.strip() and os.path.getmtime(local) > int(ct.strip()) + 60:
            nuevos_pi.append(f)
    plan["nuevos_pi"] = nuevos_pi
    return plan


def mostrar(plan):
    u = plan["unit"]
    if plan["accion"] in ("saltar", "ya"):
        print(f"{'·' if plan['accion'] == 'ya' else '–'} {u}: {plan['motivo']}")
        return
    print(f"● {u}  ←  {OWNER}/{plan['repo']}" + (f" (carpeta {plan['sub'].rstrip('/')}/ del repo)" if plan["sub"] else ""))
    if plan["accion"] == "aqui":
        print(f"    se convierte en su sitio: {plan['raiz']}")
    elif plan.get("misma"):
        print(f"    se reorganiza como el repo: el código pasa a {plan['wd_nuevo']} y el servicio con él")
        print(f"    (se copian todos tus datos; la carpeta de ahora se guarda como {plan['wd']}.antes-git-…)")
    else:
        print(f"    se clona en {plan['raiz']} y el servicio pasa a {plan['wd_nuevo']}")
        print(f"    (se copian todos tus datos de {plan['wd']}; la carpeta vieja se queda como copia)")
    print(f"    {plan['coinciden']} archivos coinciden con el repo", end="")
    if plan["distintos"]:
        print(f"; {len(plan['distintos'])} son distintos en la Pi y quedarán como en GitHub (con copia):")
        for f in plan["distintos"][:8]:
            print(f"      ~ {f}" + ("   ⚠ en la Pi es más nuevo que en GitHub" if f in plan.get("nuevos_pi", []) else ""))
        if len(plan["distintos"]) > 8:
            print(f"      … y {len(plan['distintos']) - 8} más")
    else:
        print()
    if plan.get("nuevos_pi"):
        print("    ⚠ NO se aplicará: la Pi tiene cambios que no están en GitHub. Súbelos antes (o usa --forzar " + u + ")")


def aplicar(plan):
    u, wd = plan["unit"], plan["wd"]
    ts = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    copia = os.path.join(COPIAS, f"{u[:-8]}-{ts}")
    puertos_antes = puertos(u)
    os.makedirs(copia, exist_ok=True)
    for f in plan["distintos"]:  # lo único que se sobrescribe
        src = os.path.join(plan["raiz"], f) if plan["accion"] == "aqui" else os.path.join(wd, f[len(plan["sub"]):])
        dst = os.path.join(copia, f)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copy2(src, dst)

    if plan["accion"] == "aqui":
        raiz = plan["raiz"]
        git_dir = os.path.join(raiz, ".git")
        shutil.copytree(os.path.join(plan["tmp"], "r", ".git"), git_dir)
        git(raiz, "reset", "--quiet", check=True)  # índice = GitHub; tus archivos sin tocar todavía
        git(raiz, "checkout", "--", ".", check=True)  # los archivos del repo, como en GitHub

        def deshacer():
            shutil.rmtree(git_dir, ignore_errors=True)
            for f in plan["distintos"]:
                shutil.copy2(os.path.join(copia, f), os.path.join(raiz, f))
            for f in plan["faltan"]:
                try:
                    os.remove(os.path.join(raiz, f))
                except OSError:
                    pass
    else:
        raiz, nuevo = plan["raiz"], plan["wd_nuevo"]
        if plan.get("misma"):
            apartada = wd.rstrip("/") + f".antes-git-{ts}"
            os.rename(wd, apartada)
            wd = apartada
        shutil.move(os.path.join(plan["tmp"], "r"), raiz)
        # datos: todo lo de la carpeta vieja que no es del repo (y sin pisar lo del repo)
        for actual, dirs, files in os.walk(wd):
            rel = os.path.relpath(actual, wd)
            for d in dirs:
                os.makedirs(os.path.join(nuevo, rel, d), exist_ok=True)
            for f in files:
                r = os.path.normpath(os.path.join(rel, f))
                dst = os.path.join(nuevo, r)
                if not os.path.exists(dst):
                    if os.path.islink(os.path.join(actual, f)):
                        os.symlink(os.readlink(os.path.join(actual, f)), dst)
                    else:
                        shutil.copy2(os.path.join(actual, f), dst)
        unidad = plan["props"].get("FragmentPath")
        shutil.copy2(unidad, os.path.join(copia, os.path.basename(unidad)))
        texto = open(unidad).read().replace(plan["wd"].rstrip("/"), nuevo)
        p = subprocess.run(["sudo", "tee", unidad], input=texto, text=True, capture_output=True)
        if p.returncode != 0:
            shutil.rmtree(raiz, ignore_errors=True)
            raise RuntimeError("no pude cambiar el servicio: " + p.stderr.strip())
        sh(["sudo", "systemctl", "daemon-reload"], check=True)

        def deshacer():
            subprocess.run(["sudo", "cp", os.path.join(copia, os.path.basename(unidad)), unidad])
            sh(["sudo", "systemctl", "daemon-reload"])
            shutil.move(raiz, raiz + f".fallido-{ts}")
            if plan.get("misma"):
                os.rename(wd, plan["wd"])  # la carpeta original vuelve a su sitio

    if plan["accion"] == "aqui":
        instalar_deps(u, os.path.join(plan["raiz"], plan["sub"]), os.path.join(copia, plan["sub"]), si_falta=False)
    else:
        instalar_deps(u, plan["wd_nuevo"], wd)
    sh(["sudo", "systemctl", "restart", u], timeout=120)
    print(f"    reiniciando {u} y esperando a que arranque (hasta 4 min)…", flush=True)
    if espera_activo(u, puertos_antes):
        print(f"  ✓ {u}: convertido y funcionando" + (f" (copia de lo cambiado en {copia})" if plan["distintos"] else ""))
        if plan["accion"] == "mover":
            print(f"    cuando compruebes que todo está bien, puedes borrar la copia vieja: rm -rf {wd}")
        return True
    print(f"  ✗ {u}: no arranca con la versión de GitHub; deshago y lo dejo como estaba")
    deshacer()
    sh(["sudo", "systemctl", "restart", u], timeout=120)
    _, log, _ = sh(["journalctl", "-u", u, "-n", "8", "--no-pager", "-o", "cat"])
    print("    últimas líneas del log:\n      " + "\n      ".join(log.strip().splitlines()[-8:]))
    return False


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--aplicar", action="store_true")
    ap.add_argument("--solo", nargs="*", help="solo estos servicios")
    ap.add_argument("--forzar", nargs="*", default=[], help="aplicar aunque la Pi tenga cambios más nuevos que GitHub")
    a = ap.parse_args()
    if os.geteuid() == 0:
        sys.exit("Ejecútalo como tu usuario, sin sudo (las carpetas tienen que seguir siendo tuyas).")
    if not shutil.which("git"):
        sys.exit("Falta git:  sudo apt install -y git")
    units = a.solo or bots_enlazados()
    print(f"== {'APLICANDO' if a.aplicar else 'SIMULACRO (no cambia nada)'} · {len(units)} bots\n")
    planes = []
    for u in units:
        plan = planificar(u)
        mostrar(plan)
        planes.append(plan)
    if not a.aplicar:
        print("\nNo he tocado nada. Si está bien:  python3 convertir_a_git.py --aplicar")
    else:
        print()
        for plan in planes:
            if plan["accion"] in ("aqui", "mover"):
                if plan.get("nuevos_pi") and plan["unit"] not in a.forzar:
                    print(f"  – {plan['unit']}: lo salto (la Pi tiene cambios que no están en GitHub)")
                    continue
                try:
                    aplicar(plan)
                except Exception as e:
                    print(f"  ✗ {plan['unit']}: {e}")
    for plan in planes:
        if plan.get("tmp") and os.path.isdir(plan["tmp"]):
            shutil.rmtree(plan["tmp"], ignore_errors=True)


if __name__ == "__main__":
    main()
