package net.pilgrim.statemachine.eval;

import io.micronaut.core.annotation.Introspected;
import net.pilgrim.statemachine.model.Event;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExpressionEvaluatorTest {

    @Test
    void testNullAndBlankEvaluations() {
        assertTrue(ExpressionEvaluator.evaluateCondition(null));
        assertTrue(ExpressionEvaluator.evaluateCondition("   "));
        assertNull(ExpressionEvaluator.evaluate(null));
        assertNull(ExpressionEvaluator.evaluate(""));
    }

    @Test
    void testArithmeticOperators() {
        assertEquals(5, ExpressionEvaluator.evaluate("2 + 3"));
        assertEquals(1, ExpressionEvaluator.evaluate("5 - 4"));
        assertEquals(12.0, ExpressionEvaluator.evaluate("3 * 4"));
        assertEquals(2.5, ExpressionEvaluator.evaluate("5 / 2"));
        assertEquals(1.0, ExpressionEvaluator.evaluate("5 % 2"));
        assertEquals(Double.POSITIVE_INFINITY, ExpressionEvaluator.evaluate("5 / 0"));
        assertEquals(-5.0, ExpressionEvaluator.evaluate("-5"));
        assertEquals(5.0, ExpressionEvaluator.evaluate("+5"));
        assertEquals(-2.5, ExpressionEvaluator.evaluate("- (5 / 2)"));
    }

    @Test
    void testStringConcatenationAndEscapes() {
        assertEquals("Hello World", ExpressionEvaluator.evaluate("'Hello ' + 'World'"));
        assertEquals("line1\nline2\ttab", ExpressionEvaluator.evaluate("'line1\\nline2\\ttab'"));
        assertEquals("quote'test", ExpressionEvaluator.evaluate("'quote\\'test'"));
    }

    @Test
    void testComparisonsAndLooseEquality() {
        assertTrue(ExpressionEvaluator.evaluateCondition("5 == 5"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 === 5"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 != 3"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 !== 3"));
        assertTrue(ExpressionEvaluator.evaluateCondition("3 < 5"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 <= 5"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 > 3"));
        assertTrue(ExpressionEvaluator.evaluateCondition("5 >= 5"));

        // Loose equality between numbers, strings, booleans, null
        assertTrue(ExpressionEvaluator.evaluateCondition("5 == '5'"));
        assertTrue(ExpressionEvaluator.evaluateCondition("true == 1"));
        assertFalse(ExpressionEvaluator.evaluateCondition("null == 0"));
        assertTrue(ExpressionEvaluator.evaluateCondition("'abc' < 'def'"));
    }

    @Test
    void testLogicalOperatorsAndShortCircuit() {
        assertTrue(ExpressionEvaluator.evaluateCondition("true && true"));
        assertFalse(ExpressionEvaluator.evaluateCondition("true && false"));
        assertTrue(ExpressionEvaluator.evaluateCondition("false || true"));
        assertFalse(ExpressionEvaluator.evaluateCondition("!true"));
        assertTrue(ExpressionEvaluator.evaluateCondition("!false"));

        // Short-circuit check via side-effecting PropertyResolver (skipped branches must never execute)
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ExpressionEvaluator.PropertyResolver spy = (target, prop) -> {
            calls.incrementAndGet();
            return "hit";
        };
        Map<String, Object> scope = Map.of("obj", Map.of("x", 1), "empty", "", "name", "alice");

        assertEquals(false, ExpressionEvaluator.evaluate("false && obj.x", spy, scope));
        assertEquals(0, calls.get(), "RHS of false && must not be evaluated");
        assertEquals(true, ExpressionEvaluator.evaluate("true || obj.x", spy, scope));
        assertEquals(0, calls.get(), "RHS of true || must not be evaluated");
        assertEquals("yes", ExpressionEvaluator.evaluate("true ? 'yes' : obj.x", spy, scope));
        assertEquals(0, calls.get(), "False branch of ternary must not be evaluated");
        assertEquals("no", ExpressionEvaluator.evaluate("false ? obj.x : 'no'", spy, scope));
        assertEquals(0, calls.get(), "True branch of ternary must not be evaluated");

        // ECMAScript return values for || and &&
        assertEquals("default", ExpressionEvaluator.evaluate("empty || 'default'", scope));
        assertEquals("alice", ExpressionEvaluator.evaluate("name || 'default'", scope));
        assertEquals("default", ExpressionEvaluator.evaluate("missing || null || 0 || 'default'", scope));
        assertEquals("alice", ExpressionEvaluator.evaluate("true && name", scope));
        assertEquals(0, ExpressionEvaluator.evaluate("0 && name", scope));
        assertEquals("", ExpressionEvaluator.evaluate("empty && name", scope));

        // Strict equality === / !==
        assertFalse(ExpressionEvaluator.evaluateCondition("1 === '1'"));
        assertTrue(ExpressionEvaluator.evaluateCondition("1 !== '1'"));
        assertTrue(ExpressionEvaluator.evaluateCondition("1 === 1.0"));
        assertFalse(ExpressionEvaluator.evaluateCondition("true === 1"));
        assertFalse(ExpressionEvaluator.evaluateCondition("false === 0"));
        assertFalse(ExpressionEvaluator.evaluateCondition("false === ''"));
        assertFalse(ExpressionEvaluator.evaluateCondition("null === false"));
        assertTrue(ExpressionEvaluator.evaluateCondition("null === null"));
        assertTrue(ExpressionEvaluator.evaluateCondition("'abc' === 'abc'"));

        // Trailing garbage / malformed expressions must throw
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate("1 + 2 garbage"));
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate("true )"));
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate("(1 + 2"));
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate("1 +"));

        // SCXML In('stateId') predicate
        Map<String, Object> stateScope = Map.of(ExpressionEvaluator.ACTIVE_STATE_KEY, "running");
        assertTrue(ExpressionEvaluator.evaluateCondition("In('running')", stateScope));
        assertFalse(ExpressionEvaluator.evaluateCondition("In('idle')", stateScope));
        assertTrue(ExpressionEvaluator.evaluateCondition("In('idle')", Map.of("current_state", "idle")));
    }

    @Test
    void testTernaryAndParentheses() {
        assertEquals("yes", ExpressionEvaluator.evaluate("true ? 'yes' : 'no'"));
        assertEquals("no", ExpressionEvaluator.evaluate("false ? 'yes' : 'no'"));
        assertEquals(14.0, ExpressionEvaluator.evaluate("(2 + 3) * 2 + 4"));
    }

    @Test
    void testIsTruthy() {
        assertFalse(ExpressionEvaluator.isTruthy(null));
        assertTrue(ExpressionEvaluator.isTruthy(true));
        assertFalse(ExpressionEvaluator.isTruthy(false));
        assertTrue(ExpressionEvaluator.isTruthy(1));
        assertFalse(ExpressionEvaluator.isTruthy(0));
        assertTrue(ExpressionEvaluator.isTruthy(0.5));
        assertFalse(ExpressionEvaluator.isTruthy(0.0));
        assertTrue(ExpressionEvaluator.isTruthy("hello"));
        assertFalse(ExpressionEvaluator.isTruthy(""));
        assertTrue(ExpressionEvaluator.isTruthy("false"));
        assertTrue(ExpressionEvaluator.isTruthy("0"));
        assertTrue(ExpressionEvaluator.isTruthy(new HashMap<>()));
    }

    @Introspected
    public static class DummyBean {
        private String name = "BeanName";
        public String getName() { return name; }
        public boolean isActive() { return true; }
    }

    public static class NonIntrospectedBean {
        public String getSecret() { return "top-secret"; }
    }

    @Test
    void testVariableLookupsAndResolvers() {
        Map<String, Object> scope1 = Map.of("topKey", "topVal");
        Map<String, Object> scope2 = new HashMap<>();
        Map<String, Object> nestedMap = new HashMap<>();
        nestedMap.put("exactKey", "nestedVal");
        nestedMap.put("MixedCase", "caseVal");
        scope2.put("mapData", nestedMap);
        scope2.put("bean", new DummyBean());

        Event event = new Event("TEST_EVENT", "src", Map.of("evProp", "evVal"));
        scope2.put("event$", event);

        // Exact & nested maps + case-insensitive + Event.getProperty + bean getters
        assertEquals("topVal", ExpressionEvaluator.evaluate("topKey", scope1, scope2));
        assertEquals("nestedVal", ExpressionEvaluator.evaluate("mapData.exactKey", scope1, scope2));
        assertEquals("caseVal", ExpressionEvaluator.evaluate("mapData.mixedcase", scope1, scope2));
        assertEquals("evVal", ExpressionEvaluator.evaluate("event$.evProp", scope1, scope2));
        assertEquals("BeanName", ExpressionEvaluator.evaluate("bean.name", scope1, scope2));
        assertEquals(true, ExpressionEvaluator.evaluate("bean.active", scope1, scope2));

        // Custom PropertyResolver strategy
        ExpressionEvaluator.PropertyResolver customResolver = (target, prop) -> {
            if (target instanceof String s && "length".equals(prop)) {
                return s.length();
            }
            return null;
        };
        assertEquals(5, ExpressionEvaluator.evaluate("strVar.length", customResolver, Map.of("strVar", "hello")));
        
        // Missing property / nonexistent scope
        assertNull(ExpressionEvaluator.evaluate("nonexistent", scope1));
        assertNull(ExpressionEvaluator.evaluate("mapData.missing", scope1, scope2));

        // Compile-time introspection only: non-@Introspected objects and Class/ClassLoader traversal must return null
        Map<String, Object> secScope = Map.of("bean", new DummyBean(), "plain", new NonIntrospectedBean());
        assertNull(ExpressionEvaluator.evaluate("plain.secret", secScope));
        assertNull(ExpressionEvaluator.evaluate("bean.class", secScope));
        assertNull(ExpressionEvaluator.evaluate("bean.class.classLoader", secScope));
        assertNull(ExpressionEvaluator.evaluate("bean.class.protectionDomain", secScope));
        assertNull(ExpressionEvaluator.evaluate("bean.class.module", secScope));
    }

    @Test
    void testArraysIndexingMethodsAndDomTraversal() throws Exception {
        Map<String, Object> scope = new HashMap<>();

        // Array literals & new Array(...)
        Object arr = ExpressionEvaluator.evaluate("['alpha', 'beta', 'gamma']", scope);
        assertInstanceOf(java.util.List.class, arr);
        scope.put("items", arr);

        assertEquals(3, ExpressionEvaluator.evaluate("items.length", scope));
        assertEquals("beta", ExpressionEvaluator.evaluate("items[1]", scope));
        assertEquals("alpha-beta-gamma", ExpressionEvaluator.evaluate("items.join('-')", scope));
        assertEquals(true, ExpressionEvaluator.evaluate("items.includes('gamma')", scope));

        Object arr2 = ExpressionEvaluator.evaluate("new Array(10, 20, 30)", scope);
        scope.put("nums", arr2);
        assertEquals(20, ExpressionEvaluator.evaluate("nums[1]", scope));
        assertEquals(3, ExpressionEvaluator.evaluate("nums.length", scope));

        // String methods
        assertEquals("HELLO", ExpressionEvaluator.evaluate("'  hello  '.trim().toUpperCase()", scope));
        assertEquals("ell", ExpressionEvaluator.evaluate("'hello'.substring(1, 4)", scope));

        // W3C DOM traversal
        var docBuilder = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        var doc = docBuilder.parse(new org.xml.sax.InputSource(new java.io.StringReader(
                "<catalog><item code='A1'>Widget</item><item code='B2'>Gadget</item></catalog>")));
        scope.put("catalog", doc);

        assertEquals("catalog", ExpressionEvaluator.evaluate("catalog.documentElement.tagName", scope));
        assertEquals(2, ExpressionEvaluator.evaluate("catalog.documentElement.getElementsByTagName('item').length", scope));
        assertEquals("Gadget", ExpressionEvaluator.evaluate("catalog.documentElement.getElementsByTagName('item')[1].textContent", scope));
        assertEquals("A1", ExpressionEvaluator.evaluate("catalog.documentElement.getElementsByTagName('item').item(0).getAttribute('code')", scope));
    }

    @Test
    void testDeeplyNestedUnaryAndParenthesesThrowInsteadOfStackOverflow() {
        String deepUnary = "!".repeat(200) + "true";
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate(deepUnary));

        String deepParens = "(".repeat(200) + "1" + ")".repeat(200);
        assertThrows(IllegalArgumentException.class, () -> ExpressionEvaluator.evaluate(deepParens));
    }
}
