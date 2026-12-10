package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ParserContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "parser",
        getClass().getClassLoader(),
        ParserContracts.contracts(),
        Set.of(ParserContracts.class),
        "io.github.semyonsinchenko.ladybug4j.parser",
        "io.github.semyonsinchenko.ladybug4j.parser.query",
        "io.github.semyonsinchenko.ladybug4j.parser.expression");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ParserContracts.all());
    assertEquals(ParserContracts.all().size(), registry.size());
  }

  @Test
  void everyUnsupportedSyntaxCategoryHasOnePlaceholderEntry() {
    Set<String> diagnosticIds = new HashSet<>();
    for (UnsupportedSyntax.Category category : UnsupportedSyntax.Category.values()) {
      SupportEntry entry = ParserContracts.unsupported(category);
      assertEquals(SupportStatus.PLACEHOLDER, entry.status(), category.name());
      assertTrue(ParserContracts.all().contains(entry), category.name());
      assertTrue(diagnosticIds.add(entry.diagnosticId()), category.name());
    }
    assertEquals(
        Set.of(
            "LBJ-parser-unsupported-statements",
            "LBJ-parser-unsupported-clauses",
            "LBJ-parser-unsupported-expressions"),
        diagnosticIds);
  }

  @Test
  void unsupportedSyntaxIdentifiersAreUniqueAndStable() {
    Set<Integer> codes = new HashSet<>();
    EnumSet<UnsupportedSyntax.Category> used = EnumSet.noneOf(UnsupportedSyntax.Category.class);
    for (UnsupportedSyntax feature : UnsupportedSyntax.values()) {
      assertTrue(codes.add(feature.stableCode()), feature.name());
      assertEquals(feature.name(), feature.stableName());
      assertEquals(feature, StableCodes.byCode(UnsupportedSyntax.class, feature.stableCode()));
      used.add(feature.category());
    }
    assertEquals(EnumSet.allOf(UnsupportedSyntax.Category.class), used);
    // Pinned identities: changing them breaks diagnostics consumers.
    assertEquals(1, UnsupportedSyntax.CREATE_TABLE.stableCode());
    assertEquals(48, UnsupportedSyntax.SET_CLAUSE.stableCode());
    // Codes 41 (WITH) and 51 (STAR_PROJECTION) are retired by change 115, and 42
    // (OPTIONAL_MATCH) by change 116, and 90 (SUBQUERY) and 91 (PATTERN_EXPRESSION) by change
    // 117, and 80 (ARITHMETIC_OPERATOR) and 87 (CASE_EXPRESSION) by change 119, and 89
    // (PARAMETER) by change 120, and 88 (CAST) by change 121, and 61 (RECURSIVE_RELATIONSHIP) by
    // change 152, and 43 (UNWIND) by change 153, and 40 (UNION) by change 154; none is reused.
    Set<Integer> retired = Set.of(40, 41, 42, 43, 51, 61, 80, 87, 88, 89, 90, 91);
    assertTrue(codes.stream().noneMatch(retired::contains));
    Set<String> retiredNames =
        Set.of(
            "SUBQUERY",
            "PATTERN_EXPRESSION",
            "ARITHMETIC_OPERATOR",
            "CASE_EXPRESSION",
            "PARAMETER",
            "CAST",
            "RECURSIVE_RELATIONSHIP",
            "UNWIND",
            "UNION",
            "REGEX_MATCH");
    for (UnsupportedSyntax feature : UnsupportedSyntax.values()) {
      assertTrue(!retiredNames.contains(feature.name()), feature.name());
    }
    assertEquals(81, UnsupportedSyntax.UNARY_OPERATOR.stableCode());
    assertEquals(95, UnsupportedSyntax.STAR_PROPERTY_LOOKUP.stableCode());
    assertEquals(96, UnsupportedSyntax.INVALID_UNICODE_ESCAPE.stableCode());
    assertEquals(33, UnsupportedSyntax.values().length);
  }
}
