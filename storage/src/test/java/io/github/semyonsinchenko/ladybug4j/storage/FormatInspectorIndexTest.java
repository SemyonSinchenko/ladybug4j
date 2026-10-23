package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

class FormatInspectorIndexTest {

  @Test
  void indexSectionNamesDeclarationsWithoutReadingIndexPages() throws Exception {
    java.nio.file.Path db = IndexFixtures.database();
    byte[] before = Files.readAllBytes(db);
    FormatInspector.Report first = FormatInspector.inspect(db);
    FormatInspector.Report second = FormatInspector.inspect(db);
    assertNotNull(first.indexReport());
    assertEquals(first.indexReport(), second.indexReport());
    assertTrue(first.indexReport().indexes().size() >= 15);
    FormatInspector.IndexReport.IndexScan birthday = null;
    FormatInspector.IndexReport.IndexScan stringPk = null;
    for (FormatInspector.IndexReport.IndexScan index : first.indexReport().indexes()) {
      if (index.tableName().equals("Person") && index.indexName().equals("personBirthday")) {
        birthday = index;
      }
      if (index.tableName().equals("StringPk") && index.indexName().equals("_PK")) {
        stringPk = index;
      }
    }
    assertNotNull(birthday);
    assertEquals("ART", birthday.indexType());
    assertEquals("DATE", birthday.keyType());
    assertTrue(birthday.treeSize() > 0);
    assertEquals("F2-ART", birthday.capability());
    assertEquals(IndexAccessMode.NATIVE, birthday.accessMode());
    assertNotNull(stringPk);
    assertEquals("HASH", stringPk.storageForm());
    assertEquals("I0", stringPk.capability());
    assertEquals(IndexAccessMode.REBUILT, stringPk.accessMode());
    assertTrue(stringPk.unsupportedReason().contains("STRING hash"));
    assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(db)));
  }
}
