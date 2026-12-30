from __future__ import annotations

import sys

from cli_app import launch_cli, run_self_test
from web_app import launch_web


def main() -> int:
    args = sys.argv[1:]
    if "--self-test" in args:
        return run_self_test()

    force_cli = "--cli" in args
    reactivate_only = "--reactivate-only" in args
    no_browser = "--no-browser" in args
    windowed_host = "--windowed" in args

    if not force_cli:
        try:
            return launch_web(
                reactivate_only=reactivate_only,
                open_browser=not no_browser,
                windowed_host=windowed_host,
            )
        except Exception as exc:
            print(f"No se pudo iniciar la interfaz gráfica ({exc}); cambiando a modo terminal...")

    return launch_cli(reactivate_only=reactivate_only)


if __name__ == "__main__":
    raise SystemExit(main())
