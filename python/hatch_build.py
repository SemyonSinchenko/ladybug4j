"""Wheel build hook: refuses to build a wheel without exactly one vendored jar."""

from __future__ import annotations

from pathlib import Path

from hatchling.builders.hooks.plugin.interface import BuildHookInterface


class VendoredJarCheck(BuildHookInterface):
    def initialize(self, version: str, build_data: dict) -> None:
        jars = sorted((Path(self.root) / "src/ladybug4j/jars").glob("ladybug4j-*-all.jar"))
        if len(jars) != 1:
            raise RuntimeError(
                f"the wheel needs exactly one vendored ladybug4j-<version>-all.jar in "
                f"src/ladybug4j/jars, found {[jar.name for jar in jars]}; "
                f"run ./gradlew vendorPythonJar"
            )
