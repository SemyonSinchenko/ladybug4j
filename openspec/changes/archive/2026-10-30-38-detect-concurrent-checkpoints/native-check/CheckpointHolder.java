import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Holds one Ladybug4j database open for native-check/run.sh and answers one line per command read
 * from stdin: {@code query} runs {@code MATCH (n:T) RETURN n.id} and prints {@code OK rows=<n>} or
 * {@code FAIL <diagnostic> <message>}; {@code reopen} closes and opens the database again; {@code
 * quit} closes it and exits. A one-off compatibility probe, never run by {@code check}.
 */
public final class CheckpointHolder {

  private static final String QUERY = "MATCH (n:T) RETURN n.id";

  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]);
    Database database = Database.open(path);
    System.out.println("OPENED");
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    try {
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        switch (line.trim()) {
          case "query" -> System.out.println(query(database));
          case "reopen" -> {
            database.close();
            database = Database.open(path);
            System.out.println("REOPENED");
          }
          case "quit" -> {
            System.out.println("BYE");
            return;
          }
          default -> System.out.println("UNKNOWN " + line);
        }
        System.out.flush();
      }
    } finally {
      database.close();
    }
  }

  private static String query(Database database) {
    try (Connection connection = database.connect();
        QueryResult result = connection.query(QUERY)) {
      long rows = 0;
      for (ResultBatch batch = result.next(); batch != null; batch = result.next()) {
        rows += batch.rowCount();
        batch.close();
      }
      return "OK rows=" + rows;
    } catch (QueryExecutionException failure) {
      return "FAIL " + failure.diagnosticId() + " " + failure.getMessage();
    } catch (DatabaseChangedException failure) {
      return "FAIL " + failure.diagnosticId() + " " + failure.getMessage();
    } catch (PendingArtifactException failure) {
      return "FAIL LBJ-storage-pending-artifacts " + failure.getMessage();
    } catch (RuntimeException failure) {
      return "FAIL " + failure;
    }
  }
}
