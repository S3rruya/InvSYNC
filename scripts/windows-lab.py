"""Run a command with a temporary, loopback-only MariaDB on Windows."""
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time


def run(bin_dir, command):
    with tempfile.TemporaryDirectory(prefix="invsync-sql-") as work:
        root = Path(work)
        data = root / "data"
        password = secrets.token_urlsafe(32)
        schema = "invsync_lab_" + secrets.token_hex(5)
        user_password = secrets.token_urlsafe(32)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = str(sock.getsockname()[1])
        opts = {"creationflags": getattr(subprocess, "CREATE_NO_WINDOW", 0)}
        subprocess.run([bin_dir / "mariadb-install-db.exe", "--datadir=" + str(data),
                        "--port=" + port, "--password=" + password, "--silent"],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=60, **opts)
        client = [bin_dir / "mariadb.exe", "--no-defaults", "--protocol=TCP", "-h127.0.0.1",
                  "-P" + port, "-uroot", "--batch", "--skip-column-names"]

        def sql(query):
            return subprocess.run(client, input=query, text=True, capture_output=True, timeout=5,
                                  env=dict(os.environ, MYSQL_PWD=password), **opts)

        with (root / "server.log").open("wb") as log:
            db = subprocess.Popen([bin_dir / "mariadbd.exe", "--no-defaults", "--datadir=" + str(data),
                                   "--bind-address=127.0.0.1", "--port=" + port, "--innodb-buffer-pool-size=64M",
                                   "--max-connections=100", "--console"], stdout=log, stderr=log, **opts)
            try:
                for _ in range(100):
                    if db.poll() is not None:
                        raise RuntimeError("Disposable database stopped before startup")
                    if sql("SELECT 1").returncode == 0:
                        break
                    time.sleep(0.2)
                else:
                    raise TimeoutError("Disposable database startup")
                setup = sql(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4;"
                            f"CREATE USER '{schema}'@'127.0.0.1' IDENTIFIED BY '{user_password}';"
                            f"GRANT ALL ON {schema}.* TO '{schema}'@'127.0.0.1';")
                if setup.returncode:
                    raise RuntimeError("Could not initialize the disposable schema")
                env = dict(os.environ, INVSYNC_LAB_PORT=port, INVSYNC_LAB_SCHEMA=schema,
                           INVSYNC_LAB_PASSWORD=user_password)
                return subprocess.run(command, env=env, timeout=1200, **opts).returncode
            finally:
                if db.poll() is None:
                    sql("SHUTDOWN")
                    try:
                        db.wait(20)
                    except subprocess.TimeoutExpired:
                        db.terminate()
                        db.wait(10)


if __name__ == "__main__":
    sys.exit(run(Path(sys.argv[1]).resolve(), sys.argv[2:]))
