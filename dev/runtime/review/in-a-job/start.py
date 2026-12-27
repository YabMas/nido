"""Starts the container argv.clj printed (its file's path in argv), with the stand-ins it names in its environment."""
import json, os, subprocess, sys
j = json.load(open(sys.argv[1]))
sys.exit(subprocess.run(j["argv"], env=dict(os.environ, **j["env"])).returncode)
