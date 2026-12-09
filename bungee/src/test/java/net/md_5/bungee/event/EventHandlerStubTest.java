package net.md_5.bungee.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Test;

/**
 * The shipped {@link EventHandler} stub exists because bungeecord-api does
 * not contain the annotation. If the proxy's real annotation ever differs in
 * retention/target, event dispatch silently breaks — lock the contract.
 */
class EventHandlerStubTest {

    @Test
    void stubMatchesRealAnnotationContract() {
        assertEquals("net.md_5.bungee.event.EventHandler",
                EventHandler.class.getName());

        Retention retention = EventHandler.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());

        Target target = EventHandler.class.getAnnotation(Target.class);
        assertNotNull(target);
        assertEquals(1, target.value().length);
        assertEquals(ElementType.METHOD, target.value()[0]);
    }
}
