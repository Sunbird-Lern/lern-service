package org.sunbird.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.datastax.driver.core.SimpleStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class CassandraUtilTest {

  @Test
  public void testGetPreparedStatement() {
    String keyspaceName = "sunbird";
    String tableName = "user";
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("id", "123");
    map.put("name", "John");
    map.put("email", "john@example.com");

    String query = CassandraUtil.getPreparedStatement(keyspaceName, tableName, map);

    // Expected format: INSERT INTO sunbird.user(id,name,email) VALUES (?,?,?);
    // Since map iteration order might vary if not LinkedHashMap, checking for containment is safer.

    assertTrue(query.startsWith("INSERT INTO sunbird.user("));
    assertTrue(query.contains("id"));
    assertTrue(query.contains("name"));
    assertTrue(query.contains("email"));
    assertTrue(query.contains(") VALUES (?,?,?);"));
  }

  @Test
  public void testGetUpdateQueryStatement() {
    String keyspaceName = "sunbird";
    String tableName = "user";
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("id", "123");
    map.put("name", "John");
    map.put("email", "john@example.com");

    String query = CassandraUtil.getUpdateQueryStatement(keyspaceName, tableName, map);

    // Expected format: UPDATE sunbird.user SET ... = ? ... where id = ?

    assertTrue(query.startsWith("UPDATE sunbird.user SET "));
    assertTrue(query.contains("name = ?"));
    assertTrue(query.contains("email = ?"));
    assertTrue(query.contains("where id = ?"));
  }

  @Test
  public void testGetSelectStatement() {
    String keyspaceName = "sunbird";
    String tableName = "user";
    List<String> properties = new ArrayList<>();
    properties.add("id");
    properties.add("name");

    String query = CassandraUtil.getSelectStatement(keyspaceName, tableName, properties);

    // Using string concatenation in assertion might fail due to spaces, so be careful.
    // The implementation:
    // query.append(Constants.FROM + keyspaceName + Constants.DOT + tableName + Constants.WHERE + Constants.IDENTIFIER + Constants.EQUAL + " ?; ");
    // Constants.FROM = " FROM "
    // Constants.WHERE = " where "
    // Constants.EQUAL = " = "

    String expected = "SELECT id,name FROM sunbird.user where id =  ?; ";
    assertEquals(expected, query);
  }

  @Test
  public void testGetSelectStatementVarArgs() {
      String keyspaceName = "sunbird";
      String tableName = "user";

      String query = CassandraUtil.getSelectStatement(keyspaceName, tableName, "id", "name");

      String expected = "SELECT id,name FROM sunbird.user where id =  ?; ";
      assertEquals(expected, query);
  }

  @Test
  public void testProcessExceptionForUnknownIdentifier() {
    String errorMsg = "Unknown identifier abc";
    Exception e = new Exception(errorMsg);
    String processedMsg = CassandraUtil.processExceptionForUnknownIdentifier(e);

    assertNotNull(processedMsg);
  }

  @Test
  public void testCreateConditionalUpdateQueryWithGuard() {
    Map<String, Object> pk = new LinkedHashMap<>();
    pk.put("userid", "u1");
    pk.put("courseid", "c1");
    Map<String, Object> set = new LinkedHashMap<>();
    set.put("status", 2);
    Map<String, Map<String, Object>> appends = new LinkedHashMap<>();
    appends.put("contentstatus", Collections.singletonMap("leaf-b", 2));
    Map<String, Object> guard = new LinkedHashMap<>();
    guard.put("status", 2);
    guard.put("active", null);
    SimpleStatement stmt =
        CassandraUtil.createConditionalUpdateQuery("ks", "user_enrolments", pk, set, appends, guard);

    assertEquals(
        "UPDATE ks.user_enrolments SET status = ?, contentstatus = contentstatus + ? "
            + "WHERE userid = ? AND courseid = ? IF status != ? AND active != null",
        stmt.getQueryString());
    assertEquals(5, stmt.valuesCount());
    assertEquals(
        Arrays.asList(2, Collections.singletonMap("leaf-b", 2), "u1", "c1", 2),
        Arrays.asList(stmt.getObject(0), stmt.getObject(1), stmt.getObject(2), stmt.getObject(3), stmt.getObject(4)));
  }

  @Test
  public void testCreateConditionalUpdateQueryIfExistsOnly() {
    SimpleStatement stmt =
        CassandraUtil.createConditionalUpdateQuery(
            "ks", "t", Collections.singletonMap("id", "1"), Collections.singletonMap("status", 1),
            Collections.emptyMap(), Collections.emptyMap());

    assertEquals("UPDATE ks.t SET status = ? WHERE id = ? IF EXISTS", stmt.getQueryString());
  }

  @Test(expected = IllegalArgumentException.class)
  public void testCreateConditionalUpdateQueryRejectsNoAssignments() {
    CassandraUtil.createConditionalUpdateQuery(
        "ks", "t", Collections.singletonMap("id", "1"), Collections.emptyMap(),
        Collections.emptyMap(), Collections.emptyMap());
  }
}
