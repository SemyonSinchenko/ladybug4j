# Installation

Ladybug4j runs on x86-64 Linux. Building needs a full JDK 25 and CPython 3.11 or newer.

## The `ladybug4j-cli` executable

One file with everything inside: the engine jar, the Python package and its dependencies,
a Python interpreter, and a trimmed Java runtime. The machine that runs it needs nothing else.

```bash
make cli-py JDK_HOME=/path/to/jdk-25   # → build/cli-py/dist/ladybug4j-cli (about 110 MB)
make install                           # → ~/.local/bin/ladybug4j-cli (set PREFIX to change)
```

`JDK_HOME` defaults to `JAVA_HOME`; `PYTHON=python3.13` picks another interpreter. Build on
the machine that will run the executable, or on one with the same or an older glibc.

```bash
ladybug4j-cli my.lbdb -c 'MATCH (p:Person) RETURN p.ID LIMIT 5'
ladybug4j-cli my.lbdb                  # interactive; end queries with ';', leave with :quit
ladybug4j-cli --help
```

To list the tables and properties of a database file:

```bash
make inspect DB=my.lbdb
```

Only files written by Ladybug `v0.21.1` (storage version 47) open. A file with a pending
`.wal` or `.shadow` next to it is refused.

## Other targets

`make help` lists every build, test, and packaging target.
