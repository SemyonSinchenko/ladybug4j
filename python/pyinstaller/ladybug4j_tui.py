"""Entry script of the one-file ``ladybug4j-tui`` executable built by ``make python-tui``."""

import sys

from ladybug4j.cli import tui_main

sys.exit(tui_main())
