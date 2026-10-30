"""Points the package at the JDK runtime bundled into the one-file executable.

The executable is built and tested against that runtime, so it always wins over an inherited
``JAVA_HOME``.
"""

import os
import sys

os.environ["JAVA_HOME"] = os.path.join(sys._MEIPASS, "jre")
