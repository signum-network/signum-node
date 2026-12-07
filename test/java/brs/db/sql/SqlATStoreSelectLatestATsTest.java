package brs.db.sql;

import brs.schema.tables.records.AtRecord;
import brs.schema.tables.records.AtStateRecord;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.ResultQuery;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static brs.schema.Tables.AT;
import static brs.schema.Tables.AT_STATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link SqlATStore#selectLatestATs} against an in-memory SQLite database with untrimmed AT history. */
class SqlATStoreSelectLatestATsTest {

    private static final long AT_A = 100L;
    private static final long AT_B = 200L;
    private static final long AT_NOT_REQUESTED = 300L;
    private static final int HISTORY_ROWS = 50;

    private Connection connection;
    private DSLContext ctx;
    private long nextDbId = 1;

    @BeforeEach
    void setUp() throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        ctx = DSL.using(connection, SQLDialect.SQLITE, new Settings().withRenderSchema(false));
        ctx.createTable(AT).columns(AT.fields()).execute();
        ctx.createTable(AT_STATE).columns(AT_STATE.fields()).execute();
        for (long atId : List.of(AT_A, AT_B, AT_NOT_REQUESTED)) {
            ctx.executeInsert(at(atId));
            for (int height = 1; height <= HISTORY_ROWS; height++) {
                ctx.executeInsert(atState(atId, height, height == HISTORY_ROWS));
            }
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        connection.close();
    }

    private AtRecord at(long atId) {
        AtRecord record = ctx.newRecord(AT);
        record.setDbId(nextDbId++);
        record.setId(atId);
        record.setCreatorId(1L);
        record.setName("at" + atId);
        record.setDescription("");
        record.setVersion((short) 3);
        record.setCsize(0);
        record.setDsize(0);
        record.setCUserStackBytes(0);
        record.setCCallStackBytes(0);
        record.setCreationHeight(1);
        record.setApCode(new byte[0]);
        record.setHeight(1);
        record.setLatest(true);
        record.setApCodeHashId(0L);
        return record;
    }

    private AtStateRecord atState(long atId, int height, boolean latest) {
        AtStateRecord record = ctx.newRecord(AT_STATE);
        record.setDbId(nextDbId++);
        record.setAtId(atId);
        record.setState(new byte[0]);
        record.setPrevHeight(height - 1);
        record.setNextHeight(height + 1);
        record.setSleepBetween(0);
        record.setPrevBalance(0L);
        record.setFreezeWhenSameBalance(false);
        record.setMinActivateAmount(0L);
        record.setHeight(height);
        record.setLatest(latest);
        return record;
    }

    @Test
    void selectLatestATs_GivenUntrimmedHistory_ReturnsOnlyLatestStateOfRequestedATs() {
        // Act
        List<Record> records = SqlATStore.selectLatestATs(ctx, List.of(AT_A, AT_B)).fetch();

        // Assert
        Map<Long, Integer> heightByAt = records.stream()
                .collect(Collectors.toMap(r -> r.get(AT.ID), r -> r.get(AT_STATE.HEIGHT)));
        assertEquals(Map.of(AT_A, HISTORY_ROWS, AT_B, HISTORY_ROWS), heightByAt);
    }

    @Test
    void selectLatestATs_GivenSingleId_ReturnsThatATOnly() {
        // Act
        List<Record> records = SqlATStore.selectLatestATs(ctx, List.of(AT_B)).fetch();

        // Assert
        assertEquals(1, records.size());
        assertEquals(AT_B, records.get(0).get(AT_STATE.AT_ID));
    }

    @Test
    void selectLatestATs_GivenUnknownId_ReturnsNothing() {
        // Act
        List<Record> records = SqlATStore.selectLatestATs(ctx, List.of(999L)).fetch();

        // Assert
        assertTrue(records.isEmpty());
    }

    @Test
    void selectLatestATs_GivenEmptyIds_ReturnsNothing() {
        // Act
        List<Record> records = SqlATStore.selectLatestATs(ctx, Collections.emptyList()).fetch();

        // Assert
        assertTrue(records.isEmpty());
    }

    @Test
    void selectLatestATs_GivenIds_RestrictsAtStateByIdsNotOnlyThroughTheJoin() {
        // Arrange
        ResultQuery<Record> query = SqlATStore.selectLatestATs(ctx, List.of(AT_A, AT_B));

        // Act
        String sql = ctx.renderInlined(query).replace("\"", "").replace("`", "").toLowerCase();

        // Assert
        assertTrue(sql.contains("at_state.at_id in (" + AT_A + ", " + AT_B + ")"),
                "at_state must carry its own IN list so the optimizer can use (latest, at_id): " + sql);
    }
}
