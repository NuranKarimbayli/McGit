package net.md_5.bungee.event;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Compile-time stub for BungeeCord's {@code net.md_5.bungee.event.EventHandler}.
 *
 * <p>The annotation lives in the proxy server jar, not in
 * {@code bungeecord-api}, so plugins cannot reference it at compile time.
 * This stub carries the identical fully-qualified name, so the bytecode
 * annotation descriptor matches the real annotation; at runtime the plugin
 * classloader's parent-first delegation resolves it to the server's class.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface EventHandler {
}
