package net.pilgrim.statemachine.action;

import net.pilgrim.statemachine.eval.ExpressionEvaluator;
import net.pilgrim.statemachine.model.Event;
import net.pilgrim.statemachine.runtime.StateMachineSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * SCXML {@code <log label="..." expr="..."/>} diagnostic logging action.
 */
public record LogAction(String label, String expr) implements Action {

    private static final Logger LOG = LoggerFactory.getLogger(LogAction.class);

    @Override
    public void execute(StateMachineSession session, Event event) {
        Object val = null;
        if (expr != null && !expr.isBlank()) {
            val = ExpressionEvaluator.evaluate(expr, session.getVariables(),
                    event != null ? Map.of("event$", event) : Map.of());
        }
        if (label != null && !label.isBlank()) {
            LOG.info("[{}] {}: {}", session.getSessionId(), label, val);
        } else {
            LOG.info("[{}] {}", session.getSessionId(), val);
        }
    }
}
