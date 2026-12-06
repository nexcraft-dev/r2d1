package dev.nexcraft.r2d1.d1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.nexcraft.r2d1.annotation.Document;
import dev.nexcraft.r2d1.annotation.Index;
import dev.nexcraft.r2d1.d1.internal.sql.D1Parameter;
import dev.nexcraft.r2d1.d1.internal.transport.ScriptedD1Transport;
import dev.nexcraft.r2d1.spi.DocumentKey;
import dev.nexcraft.r2d1.spi.IndexEntry;
import dev.nexcraft.r2d1.spi.IndexValue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class D1RevisionTest {

  private static final String GUARDED_UPSERT =
      "INSERT INTO \"users\" (\"document_id\", \"country\", \"_rev\") VALUES (?1, ?2, ?3) "
          + "ON CONFLICT(\"document_id\") DO UPDATE SET \"country\" = excluded.\"country\", "
          + "\"_rev\" = excluded.\"_rev\" WHERE excluded.\"_rev\" >= \"users\".\"_rev\" "
          + "RETURNING \"document_id\"";

  @Test
  void createsTheRevisionColumnWithTheTableWhenRevisionsAreEnabled() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    transport.expect("PRAGMA table_info(\"users\")");
    transport.expect(
        "CREATE TABLE IF NOT EXISTS \"users\" (\"document_id\" TEXT PRIMARY KEY NOT NULL, "
            + "\"country\" TEXT NOT NULL, \"_rev\" INTEGER NOT NULL DEFAULT 0)");
    transport.expect("PRAGMA table_info(\"users\")", fullColumns(true));
    expectIndex(transport);

    D1IndexStore.withRevisions(transport, true).initialize(User.class).toCompletableFuture().join();

    transport.assertExhausted();
  }

  @Test
  void addsTheRevisionColumnToAnExistingTableThatHasRows() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    transport.expect("PRAGMA table_info(\"users\")", fullColumns(false));
    transport.expect("ALTER TABLE \"users\" ADD COLUMN \"_rev\" INTEGER NOT NULL DEFAULT 0");
    expectIndex(transport);

    D1IndexStore.withRevisions(transport, true).initialize(User.class).toCompletableFuture().join();

    transport.assertExhausted();
    assertThat(transport.statements()).noneMatch(s -> s.sql().contains("has_rows"));
  }

  @Test
  void keepsAnExistingRevisionColumnUntouched() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    transport.expect("PRAGMA table_info(\"users\")", fullColumns(true));
    expectIndex(transport);

    D1IndexStore.withRevisions(transport, true).initialize(User.class).toCompletableFuture().join();

    transport.assertExhausted();
  }

  @Test
  void rejectsARevisionColumnWithTheWrongType() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    List<Map<String, Object>> columns = new java.util.ArrayList<>(fullColumns(false));
    columns.add(Map.of("name", "_rev", "type", "TEXT", "notnull", 1L, "pk", 0L));
    transport.expect("PRAGMA table_info(\"users\")", columns);

    assertThatThrownBy(
            () ->
                D1IndexStore.withRevisions(transport, true)
                    .initialize(User.class)
                    .toCompletableFuture()
                    .join())
        .hasRootCauseMessage("D1 schema is incompatible for collection users at column _rev");
  }

  @Test
  void leavesTheSchemaAloneWhenRevisionsAreDisabled() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    transport.expect("PRAGMA table_info(\"users\")", fullColumns(true));
    expectIndex(transport);

    new D1IndexStore(transport).initialize(User.class).toCompletableFuture().join();

    transport.assertExhausted();
    assertThat(transport.statements()).noneMatch(s -> s.sql().contains("ALTER"));
  }

  @Test
  void guardedUpsertWritesTheRevisionAndReportsWhetherARowChanged() {
    ScriptedD1Transport transport = readyStore();
    transport.expect(GUARDED_UPSERT, List.of(Map.of("document_id", "user-1")));
    transport.expect(GUARDED_UPSERT, List.of());
    D1IndexStore store = initialized(transport);

    boolean applied = store.upsert(entry(), 7L).toCompletableFuture().join();
    boolean rejected = store.upsert(entry(), 3L).toCompletableFuture().join();

    assertThat(applied).isTrue();
    assertThat(rejected).isFalse();
    assertThat(transport.statements().get(transport.statements().size() - 2).parameters())
        .containsExactly(
            new D1Parameter.TextParameter("user-1"),
            new D1Parameter.TextParameter("NZ"),
            new D1Parameter.IntegerParameter(7L));
  }

  @Test
  void upsertWithoutRevisionsKeepsTheOriginalStatement() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    expectColumns(transport, false);
    transport.expect(
        "INSERT INTO \"users\" (\"document_id\", \"country\") VALUES (?1, ?2) "
            + "ON CONFLICT(\"document_id\") DO UPDATE SET \"country\" = excluded.\"country\"");
    D1IndexStore store = new D1IndexStore(transport);
    store.initialize(User.class).toCompletableFuture().join();

    assertThat(store.supportsRevisions()).isFalse();
    assertThat(store.upsert(entry(), 9L).toCompletableFuture().join()).isTrue();
    transport.assertExhausted();
  }

  @Test
  void deleteRowReportsWhetherARowWasRemoved() {
    ScriptedD1Transport transport = readyStore();
    transport.expectChanges("DELETE FROM \"users\" WHERE \"document_id\" = ?1", 1L);
    transport.expectChanges("DELETE FROM \"users\" WHERE \"document_id\" = ?1", 0L);
    D1IndexStore store = initialized(transport);
    DocumentKey key = new DocumentKey("users", "user-1");

    assertThat(store.deleteRow(key).toCompletableFuture().join()).isTrue();
    assertThat(store.deleteRow(key).toCompletableFuture().join()).isFalse();
  }

  @Test
  void reservesTheRevisionFieldName() {
    assertThatThrownBy(
            () -> new D1IndexStore(new ScriptedD1Transport()).initialize(ReservedRevision.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("indexed field name is reserved by R2D1: _rev");
  }

  private static ScriptedD1Transport readyStore() {
    ScriptedD1Transport transport = new ScriptedD1Transport();
    expectColumns(transport, true);
    return transport;
  }

  private static D1IndexStore initialized(ScriptedD1Transport transport) {
    D1IndexStore store = D1IndexStore.withRevisions(transport, true);
    store.initialize(User.class).toCompletableFuture().join();
    return store;
  }

  private static void expectColumns(ScriptedD1Transport transport, boolean revision) {
    transport.expect("PRAGMA table_info(\"users\")", fullColumns(revision));
    expectIndex(transport);
  }

  private static void expectIndex(ScriptedD1Transport transport) {
    List<Map<String, Object>> indexes = List.of(Map.of("name", "idx_users_country"));
    transport.expect("PRAGMA index_list(\"users\")", indexes);
    transport.expect("PRAGMA index_list(\"users\")", indexes);
    transport.expect(
        "PRAGMA index_info(\"idx_users_country\")", List.of(Map.of("name", "country")));
  }

  private static List<Map<String, Object>> fullColumns(boolean revision) {
    List<Map<String, Object>> columns = new java.util.ArrayList<>();
    columns.add(Map.of("name", "document_id", "type", "TEXT", "notnull", 1L, "pk", 1L));
    columns.add(Map.of("name", "country", "type", "TEXT", "notnull", 1L, "pk", 0L));
    if (revision) {
      columns.add(Map.of("name", "_rev", "type", "INTEGER", "notnull", 1L, "pk", 0L));
    }
    return columns;
  }

  private static IndexEntry entry() {
    return new IndexEntry(
        new DocumentKey("users", "user-1"), Map.of("country", new IndexValue.StringValue("NZ")));
  }

  @Document("users")
  private static final class User {
    @Index private String country;
  }

  @Document("users")
  private static final class ReservedRevision {
    @Index private String _rev;
  }
}
