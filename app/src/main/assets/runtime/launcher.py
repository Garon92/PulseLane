"""Run the pinned downloader in an isolated, cancellable process group."""
import os
import runpy
import sys

pid_file = sys.argv[1]
os.setsid()
with open(pid_file, "x", encoding="ascii") as handle:
    handle.write(str(os.getpid()))
sys.argv = sys.argv[2:]
runpy.run_path(sys.argv[0], run_name="__main__")
