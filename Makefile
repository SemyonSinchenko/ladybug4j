# The entry point for humans. Gradle stays the build; every Gradle command a person is expected
# to run has a target here. `make help` lists them.
#
# JDK_HOME must be a full JDK 25. PYTHON must be CPython 3.11+. Variables in capitals are
# overridable on the command line, e.g. `make profile-query DB=x.lbdb QUERY='MATCH ...'`.

JDK_HOME ?= $(JAVA_HOME)
PYTHON ?= python3
PREFIX ?= $(HOME)/.local

# Every recipe, including Gradle and the launcher, runs on JDK_HOME.
export JAVA_HOME := $(JDK_HOME)
GRADLE := ./gradlew --no-daemon
# --foreground keeps commands in the terminal's foreground process group. Plain timeout moves
# them into a background group, where Gradle hangs after a build run from an interactive shell.
TIMEOUT := timeout --foreground
# make server-load defaults.
comma := ,
LOAD_URI = $(if $(URI),$(URI),bolt://localhost:7687)
LOAD_CLIENTS = $(if $(CLIENTS),$(CLIENTS),1$(comma)4$(comma)16$(comma)64)
LOAD_SECONDS = $(if $(SECONDS),$(SECONDS),30)
LOAD_WARMUP = $(if $(WARMUP),$(WARMUP),5)

.DEFAULT_GOAL := help
.PHONY: help check-jdk build test server-dist server-run server-load allocation-test gc-test capacity-test integration-test check slow-check format check-format \
	compatibility-fixtures differential-test dist fat-jar publish-local inspect inspect-usage support-matrix stage-seed binary-files check-binary-files build-manifest \
	python-test python-wheel jmh-smoke profile-query bench-jar bench-run repeat-test cli-py python-tui install clean-cli-py \
	ldbc-dataset ldbc-capture ldbc-compatibility hf-dataset temporal-dataset temporal-capture native-bench \
	types-dataset types-queries fanout-dataset fanout-queries scenario-dataset scenario-queries \
	compute-queries compute-capture bench-matrix bench-report

help:
	@echo "Build and test"
	@echo "  build                   compile, test, and run every check (gradle build)"
	@echo "  test                    unit tests"
	@echo "  allocation-test         heap allocation checks, one at a time (part of slow-check)"
	@echo "  gc-test                 checks that need a garbage collection (not part of check)"
	@echo "  capacity-test           engine tests with 1024 and 16384 rows per batch (not part of check)"
	@echo "  integration-test        generated-stage and vector smoke tests"
	@echo "  check                   the quick gate: formatting, then every check except the slow tests"
	@echo "  slow-check              the full gate: check, then the slow and allocation tests"
	@echo "  format                  format Java sources"
	@echo "  check-format            verify Java formatting"
	@echo "  compatibility-fixtures  verify committed native fixtures"
	@echo "  differential-test       native oracle differential run (needs the native oracle)"
	@echo "  repeat-test MODULE=<module> CLASS=<test class> [METHOD=<name>] [COUNT=50] [PARALLEL=<n>] [JVM_ARGS=<args>]"
	@echo "                          run one test class COUNT times, PARALLEL at once, each in a fresh JVM"
	@echo "Artifacts"
	@echo "  dist                    launcher distribution in build/install/ladybug4j"
	@echo "  fat-jar                 main/build/libs/ladybug4j-<version>-all.jar"
	@echo "  publish-local           module jars, sources and a BOM in the Maven repository build/repo"
	@echo "  server-dist             Bolt server distribution in server/build/install/ladybug4j-server"
	@echo "  server-run DB=<dir> [USERS=\"name=password ...\"] [PORT=7687] [ARGS=\"...\"]"
	@echo "                          serve a database to Bolt drivers (no USERS: anyone may connect)"
	@echo "  server-load QUERY=<text> [URI=bolt://localhost:7687] [CLIENTS=1,4,16,64] [SECONDS=30] [WARMUP=5]"
	@echo "              [LOAD_USER=<name> LOAD_PASSWORD=<pw>]"
	@echo "                          queries per second and latency of many clients against a running server"
	@echo "  inspect DB=<file>       offline format and catalog report of a database file"
	@echo "  support-matrix          regenerate support-matrix.json"
	@echo "  stage-seed              regenerate the code generator's stage seed"
	@echo "  binary-files            list the checksums of staged binary files"
	@echo "  check-binary-files      check staged binary files against that list"
	@echo "  build-manifest          regenerate build-manifest.json"
	@echo "Python"
	@echo "  python-test             pytest suite of the python/ package, slow tests included"
	@echo "  python-wheel            build/python/dist/ladybug4j-<version>-py3-none-any.whl"
	@echo "  cli-py                  one-file executable build/cli-py/dist/ladybug4j-cli"
	@echo "  python-tui              one-file terminal interface build/cli-py/dist/ladybug4j-tui"
	@echo "  install                 install ladybug4j-cli into PREFIX/bin (default ~/.local/bin)"
	@echo "  clean-cli-py            remove the executables' build directory"
	@echo "Performance (local smoke only; full runs are maintainer-run)"
	@echo "  jmh-smoke [INCLUDE=<regex>] [JFR=true] [PARAMS=\"name=a,b;other=c\"]"
	@echo "  profile-query DB=<file> QUERY=<text|@file> [CODEGEN=interpreted|eager|tiered|adaptive] [WARMUPS=<n>]"
	@echo "  bench-jar               benchmark/build/libs/ladybug4j-<version>-bench.jar"
	@echo "  bench-run DB=<file> QUERIES=<file> [MODES=interpreted,eager,tiered] [CPUS=0-3] [ARGS=\"...\"]"
	@echo "                          measure queries warm and cold into one JSON result file"
	@echo "                          (ARGS takes more runner options; see ARGS=--help)"
	@echo "  native-bench DB=<file> QUERIES=<file> [THREADS=1] [CPUS=0-3] [ARGS=\"...\"]"
	@echo "                          measure the same queries on the original Ladybug library"
	@echo "  bench-matrix PLAN=<name> RESULTS=<dir>"
	@echo "                          run a benchmark plan (benchmark/harness/matrix/plans/<name>.json):"
	@echo "                          ladybug4j and the original Ladybug side by side; resumable"
	@echo "  bench-report RESULTS=<dir> [OUT=<file.md>]"
	@echo "                          compare the two engines query by query from a plan's results"
	@echo "Datasets (downloads go to .build-cache/datasets/, never committed)"
	@echo "  ldbc-dataset [SCALE=0.1]"
	@echo "                          download and build the LDBC social network database"
	@echo "                          (SCALE=1 is not available yet)"
	@echo "  ldbc-capture DB=<file>  record the reference results of the LDBC database"
	@echo "  ldbc-compatibility DB=<file> [THREADS=1,4] [REGION=false]"
	@echo "                          compare ladybug4j with the recorded results, with 1 and 4 threads"
	@echo "                          (REGION=false: free query memory piece by piece, for comparison)"
	@echo "  hf-dataset NAME=<name>  download a pinned Hugging Face dataset"
	@echo "  temporal-dataset [SCALE=small]"
	@echo "  types-dataset [SCALE=small]     the typed experiment database (tiny, small, medium or large)"
	@echo "  types-queries                   regenerate the typed experiment query files and pins"
	@echo "  fanout-dataset                  the fan-out database: nodes with 1 to 1024 neighbours"
	@echo "  fanout-queries                  regenerate the fan-out query file and pins"
	@echo "  scenario-dataset [SCALE=small]  the scenario database: hub accounts, transfers, typed columns"
	@echo "  scenario-queries                regenerate the scenario query file and pins"
	@echo "  compute-queries                 regenerate the compute query files (CPU-bound expressions)"
	@echo "  compute-capture DATASET=ldbc-snb-sf1|types-small DB=<path>"
	@echo "                                  record native results of the compute queries on that database"
	@echo "                          generate and build the timestamped transfers database"
	@echo "  temporal-capture DB=<file>"
	@echo "                          record the reference results of the timestamped transfers queries"

check-jdk:
	@test -n "$(JDK_HOME)" || { echo "set JDK_HOME (or JAVA_HOME) to a JDK 25"; exit 2; }
	@grep -q '^JAVA_VERSION="25[."]' "$(JDK_HOME)/release" || { echo "JDK_HOME=$(JDK_HOME) is not a JDK 25"; exit 2; }

build: check-jdk
	$(TIMEOUT) 1800s $(GRADLE) build

test: check-jdk
	$(TIMEOUT) 1200s $(GRADLE) test

allocation-test: check-jdk
	$(TIMEOUT) 1800s $(GRADLE) allocationTest

# The modules whose behaviour depends on the batch size, once per size; each run takes about as
# long as their unit tests.
CAPACITY_MODULES := :graph :processor :codegen :main
capacity-test: check-jdk
	$(TIMEOUT) 2400s $(GRADLE) $(addsuffix :capacityTest,$(CAPACITY_MODULES)) -PvectorCapacity=1024
	$(TIMEOUT) 2400s $(GRADLE) $(addsuffix :capacityTest,$(CAPACITY_MODULES)) -PvectorCapacity=16384

gc-test: check-jdk
	$(TIMEOUT) 600s $(GRADLE) gcTest

integration-test: check-jdk
	$(TIMEOUT) 1200s $(GRADLE) integrationTest

check: check-jdk
	$(TIMEOUT) 600s $(GRADLE) checkFormat
	$(TIMEOUT) 1800s $(GRADLE) check

slow-check: check-jdk
	$(TIMEOUT) 600s $(GRADLE) checkFormat
	$(TIMEOUT) 3600s $(GRADLE) slowCheck

format: check-jdk
	$(TIMEOUT) 600s $(GRADLE) format

check-format: check-jdk
	$(TIMEOUT) 600s $(GRADLE) checkFormat

compatibility-fixtures: check-jdk
	$(TIMEOUT) 1200s $(GRADLE) :benchmark:compatibilityFixtures

differential-test: check-jdk
	$(TIMEOUT) 1800s $(GRADLE) :benchmark:differentialTest

dist: check-jdk
	$(TIMEOUT) 900s $(GRADLE) installShellDist
	@echo "launcher: build/install/ladybug4j/bin/ladybug4j"

fat-jar: check-jdk
	$(TIMEOUT) 900s $(GRADLE) :main:fatJar

publish-local: check-jdk
	$(TIMEOUT) 900s $(GRADLE) publishAllPublicationsToBuildRepository
	@echo "repository: build/repo (group io.github.semyonsinchenko, BOM ladybug4j-bom)"

server-dist: check-jdk
	$(TIMEOUT) 900s $(GRADLE) :server:installDist
	@echo "server: server/build/install/ladybug4j-server/bin/ladybug4j-server"

server-run: server-dist
	@test -n "$(DB)" || { echo "usage: make server-run DB=<database dir> [USERS=\"name=password ...\"] [PORT=7687]"; exit 2; }
	JAVA_HOME=$(JDK_HOME) server/build/install/ladybug4j-server/bin/ladybug4j-server \
	  --ladybug4j.database.path=$(DB) --ladybug4j.bolt.port=$(or $(PORT),7687) \
	  $(if $(USERS),$(foreach u,$(USERS),--ladybug4j.auth.users.$(firstword $(subst =, ,$(u)))=$(word 2,$(subst =, ,$(u)))),--ladybug4j.auth.mode=none) \
	  $(ARGS)

server-load: check-jdk
	@test -n "$(QUERY)" || { echo "usage: make server-load QUERY=<text> [URI=...] [CLIENTS=1,4,16,64] [SECONDS=30]"; exit 2; }
	$(TIMEOUT) 3600s $(GRADLE) -q :server:boltLoad \
	  "-PloadArgs=$(LOAD_URI)|$(QUERY)|$(LOAD_CLIENTS)|$(LOAD_SECONDS)|$(LOAD_WARMUP)$(if $(LOAD_USER),|$(LOAD_USER)|$(LOAD_PASSWORD))"

inspect: inspect-usage dist
	$(TIMEOUT) 300s build/install/ladybug4j/bin/ladybug4j inspect "$(DB)"

inspect-usage:
	@test -n "$(DB)" || { echo "usage: make inspect DB=<database file>"; exit 2; }

support-matrix: check-jdk
	$(TIMEOUT) 900s $(GRADLE) :main:writeSupportMatrix

binary-files:
	$(TIMEOUT) 300s python3 tools/check_binary_files.py --update

check-binary-files:
	$(TIMEOUT) 300s python3 tools/check_binary_files.py

stage-seed: check-jdk
	$(TIMEOUT) 900s $(GRADLE) :main:writeStageSeed

build-manifest: check-jdk
	$(TIMEOUT) 900s $(GRADLE) generateBuildManifest

python-test: check-jdk
	$(TIMEOUT) 1200s $(GRADLE) pythonTest pythonSlowTest -Ppython=$(PYTHON)

python-wheel: check-jdk
	$(TIMEOUT) 900s $(GRADLE) pythonWheel -Ppython=$(PYTHON)

jmh-smoke: check-jdk
	$(TIMEOUT) 3600s $(GRADLE) jmh -Ppreset=smoke $(if $(INCLUDE),-Pinclude='$(INCLUDE)') $(if $(JFR),-Pjfr=$(JFR)) $(if $(PARAMS),-Pparams='$(PARAMS)')

profile-query: check-jdk
	@test -n "$(DB)" -a -n "$(QUERY)" || { echo "usage: make profile-query DB=<file> QUERY=<text|@file>"; exit 2; }
	$(TIMEOUT) 1800s $(GRADLE) :benchmark:profileQuery -Pdb='$(DB)' -Pquery='$(QUERY)' \
		$(if $(CODEGEN),-Pcodegen=$(CODEGEN)) $(if $(WARMUPS),-Pwarmups=$(WARMUPS))

bench-jar: check-jdk
	$(TIMEOUT) 900s $(GRADLE) :benchmark:fatJarWithBenchmark

# The runner bounds each query with its own fork timeout; BENCH_TIMEOUT bounds the whole run.
BENCH_TIMEOUT ?= 7200s
BENCH_JAR = benchmark/build/libs/ladybug4j-$(shell sed -n 's/^ *version = "\(.*\)"$$/\1/p' build.gradle.kts | head -n 1)-bench.jar

bench-run: bench-jar
	@test -n "$(DB)" -a -n "$(QUERIES)" || [ "$(ARGS)" = "--help" ] || { echo "usage: make bench-run DB=<file> QUERIES=<file> [MODES=...] [CPUS=...] [ARGS=\"...\"]"; exit 2; }
	$(TIMEOUT) $(BENCH_TIMEOUT) "$(JDK_HOME)/bin/java" --add-modules jdk.incubator.vector \
		-jar $(BENCH_JAR) \
		$(if $(DB),--db '$(DB)') $(if $(QUERIES),--queries '$(QUERIES)') \
		$(if $(MODES),--modes '$(MODES)') $(if $(CPUS),--cpus '$(CPUS)') $(ARGS)

ldbc-dataset:
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py ldbc --scale $(or $(SCALE),0.1)

ldbc-capture:
	@test -n "$(DB)" || { echo "usage: make ldbc-capture DB=<database file>"; exit 2; }
	$(TIMEOUT) 2400s $(PYTHON) benchmark/harness/datasets/datasets.py capture --db '$(DB)'

ldbc-compatibility: check-jdk
	@test -n "$(DB)" || { echo "usage: make ldbc-compatibility DB=<database file> [THREADS=1,4]"; exit 2; }
	$(TIMEOUT) 2400s $(GRADLE) :benchmark:ldbcCompatibility -Pdb='$(DB)' $(if $(THREADS),-Pthreads=$(THREADS)) $(if $(REGION),-PexecutionRegion=$(REGION))

hf-dataset:
	@test -n "$(NAME)" || { echo "usage: make hf-dataset NAME=<dataset name>"; exit 2; }
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py hf '$(NAME)'

temporal-dataset:
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py temporal --scale $(or $(SCALE),small)

types-dataset:
	$(TIMEOUT) 28800s $(PYTHON) benchmark/harness/datasets/datasets.py types --scale $(or $(SCALE),small)

types-queries:
	$(TIMEOUT) 1800s $(PYTHON) benchmark/harness/datasets/datasets.py pin-types

fanout-dataset:
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py fanout

scenario-dataset:
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py scenario --scale $(or $(SCALE),small)

scenario-queries:
	$(TIMEOUT) 1800s $(PYTHON) benchmark/harness/datasets/datasets.py pin-scenario

compute-queries:
	$(TIMEOUT) 60s $(PYTHON) benchmark/harness/workload/compute/generate.py

compute-capture:
	@test -n "$(DATASET)" -a -n "$(DB)" || { echo "usage: make compute-capture DATASET=ldbc-snb-sf1|types-small DB=<path>"; exit 2; }
	$(TIMEOUT) 3600s $(PYTHON) benchmark/harness/datasets/datasets.py capture-compute --dataset $(DATASET) --db $(DB)

# A plan bounds every fork itself; MATRIX_TIMEOUT bounds the whole plan.
MATRIX_TIMEOUT ?= 86400s

bench-matrix: bench-jar
	@test -n "$(PLAN)" -a -n "$(RESULTS)" || { echo "usage: make bench-matrix PLAN=<name> RESULTS=<dir>"; exit 2; }
	JAVA_HOME="$(JDK_HOME)" $(TIMEOUT) $(MATRIX_TIMEOUT) $(PYTHON) benchmark/harness/matrix/matrix.py run \
		--plan benchmark/harness/matrix/plans/$(PLAN).json --results '$(RESULTS)'

bench-report:
	@test -n "$(RESULTS)" || { echo "usage: make bench-report RESULTS=<dir> [OUT=<file.md>]"; exit 2; }
	$(TIMEOUT) 600s $(PYTHON) benchmark/harness/matrix/report.py '$(RESULTS)' $(if $(OUT),--out '$(OUT)')

fanout-queries:
	$(TIMEOUT) 1800s $(PYTHON) benchmark/harness/datasets/datasets.py pin-fanout

temporal-capture:
	@test -n "$(DB)" || { echo "usage: make temporal-capture DB=<database file>"; exit 2; }
	$(TIMEOUT) 2400s $(PYTHON) benchmark/harness/datasets/datasets.py capture-temporal --db '$(DB)'

native-bench:
	@test -n "$(DB)" -a -n "$(QUERIES)" || [ "$(ARGS)" = "--help" ] || { echo "usage: make native-bench DB=<file> QUERIES=<file> [THREADS=...] [CPUS=...] [ARGS=\"...\"]"; exit 2; }
	$(TIMEOUT) $(BENCH_TIMEOUT) $(PYTHON) benchmark/harness/datasets/native_runner.py \
		$(if $(DB),--db '$(DB)') $(if $(QUERIES),--queries '$(QUERIES)') \
		$(if $(THREADS),--threads '$(THREADS)') $(if $(CPUS),--cpus '$(CPUS)') $(ARGS)

repeat-test: check-jdk
	@test -n "$(MODULE)" -a -n "$(CLASS)" || { echo "usage: make repeat-test MODULE=<module> CLASS=<test class> [METHOD=<name>] [COUNT=50] [PARALLEL=<n>] [JVM_ARGS=<args>]"; exit 2; }
	$(TIMEOUT) 7200s $(GRADLE) :$(MODULE):repeatTest -PrepeatClass='$(CLASS)' \
		$(if $(METHOD),-PrepeatMethod='$(METHOD)') $(if $(COUNT),-PrepeatCount=$(COUNT)) \
		$(if $(PARALLEL),-PrepeatParallel=$(PARALLEL)) $(if $(JVM_ARGS),-PrepeatJvmArgs='$(JVM_ARGS)')

# One-file executables ladybug4j-cli and ladybug4j-tui: the ladybug4j wheel (with its vendored
# fat jar), its pinned Python dependencies including the tui extra, a CPython interpreter, and a
# jlink-trimmed JDK 25 runtime, packed by PyInstaller. Both share one venv and one runtime from
# cli-py-prepare. Native code in the executables links against the build machine's glibc, so
# build them on (or for) the machine that runs them.

CLI_BUILD := build/cli-py
CLI_VENV := $(CLI_BUILD)/venv
CLI_JRE := $(CLI_BUILD)/jre
CLI_EXECUTABLE := $(CLI_BUILD)/dist/ladybug4j-cli
TUI_EXECUTABLE := $(CLI_BUILD)/dist/ladybug4j-tui

# Textual imports its widgets lazily and Pygments its lexers by name, so PyInstaller's analysis
# misses them without these flags; both executables carry them, so `ladybug4j-cli --tui` works.
PYINSTALLER_TUI_FLAGS := --collect-submodules textual --collect-data textual --hidden-import pygments.lexers.graph

# Modules jdeps cannot see: the engine's incubator Vector API, sun.misc.Unsafe users (Arrow),
# management beans for allocation accounting, and JFR events.
CLI_EXTRA_MODULES := jdk.incubator.vector,jdk.unsupported,jdk.management,jdk.jfr,jdk.zipfs

cli-py: $(CLI_EXECUTABLE)

python-tui: $(TUI_EXECUTABLE)

install: $(CLI_EXECUTABLE)
	install -D -m 755 $(CLI_EXECUTABLE) $(PREFIX)/bin/ladybug4j-cli
	@echo "installed $(PREFIX)/bin/ladybug4j-cli"

clean-cli-py:
	rm -rf $(CLI_BUILD)

# Always delegates to Gradle and PyInstaller; both skip work that is up to date.
.PHONY: cli-py-prepare $(CLI_EXECUTABLE) $(TUI_EXECUTABLE)
cli-py-prepare: check-jdk
	@test -x "$(JDK_HOME)/bin/jlink" || { echo "JDK_HOME=$(JDK_HOME) has no jlink"; exit 2; }
	$(TIMEOUT) 900s $(GRADLE) pythonWheel -Ppython=$(PYTHON)
	test -x $(CLI_VENV)/bin/python || { rm -rf $(CLI_VENV) && $(TIMEOUT) 120s $(PYTHON) -m venv $(CLI_VENV); }
	$(TIMEOUT) 600s $(CLI_VENV)/bin/python -m pip install --disable-pip-version-check \
		--require-hashes -r python/requirements-cli.lock
	$(TIMEOUT) 120s $(CLI_VENV)/bin/python -m pip install --disable-pip-version-check \
		--no-deps --force-reinstall build/python/dist/ladybug4j-*-py3-none-any.whl
	rm -rf $(CLI_JRE)
	modules=$$($(TIMEOUT) 300s "$(JDK_HOME)/bin/jdeps" --multi-release 25 --ignore-missing-deps \
			--print-module-deps python/src/ladybug4j/jars/ladybug4j-*-all.jar \
			$$($(CLI_VENV)/bin/python -c 'import jpype, pathlib; print(pathlib.Path(jpype.__file__).parent.parent / "org.jpype.jar")')) \
		&& $(TIMEOUT) 300s "$(JDK_HOME)/bin/jlink" --add-modules "$$modules,$(CLI_EXTRA_MODULES)" \
			--strip-debug --no-header-files --no-man-pages --output $(CLI_JRE)

$(CLI_EXECUTABLE): cli-py-prepare
	$(TIMEOUT) 900s $(CLI_VENV)/bin/pyinstaller --noconfirm --clean --log-level WARN --onefile \
		--name ladybug4j-cli \
		--distpath $(CLI_BUILD)/dist --workpath $(CLI_BUILD)/work --specpath $(CLI_BUILD) \
		--collect-data ladybug4j $(PYINSTALLER_TUI_FLAGS) \
		--add-data "$(abspath $(CLI_JRE)):jre" \
		--runtime-hook $(abspath python/pyinstaller/runtime_hook.py) \
		$(abspath python/pyinstaller/ladybug4j_cli.py)
	@ls -lh $(CLI_EXECUTABLE)

$(TUI_EXECUTABLE): cli-py-prepare
	$(TIMEOUT) 900s $(CLI_VENV)/bin/pyinstaller --noconfirm --clean --log-level WARN --onefile \
		--name ladybug4j-tui \
		--distpath $(CLI_BUILD)/dist --workpath $(CLI_BUILD)/work --specpath $(CLI_BUILD) \
		--collect-data ladybug4j $(PYINSTALLER_TUI_FLAGS) \
		--add-data "$(abspath $(CLI_JRE)):jre" \
		--runtime-hook $(abspath python/pyinstaller/runtime_hook.py) \
		$(abspath python/pyinstaller/ladybug4j_tui.py)
	@ls -lh $(TUI_EXECUTABLE)
