package io.github.zer0drv.dsh.plugin;

import io.github.zer0drv.dsh.core.Tool;

/**
 * ServiceLoader entry point for multi-tool plugins. Providers start in JAR filename
 * order. Their close callbacks run in reverse order, including on partial startup.
 */
public interface Plugin extends AutoCloseable {
    void start(Context context) throws Exception;

    @Override
    default void close() throws Exception {}

    interface Context {
        /** Registration is valid during start only. The plugin owns its services' lifetimes. */
        void provide(String name, Object service);

        /** Service interfaces must be visible to both class loaders. */
        <T> T require(String name, Class<T> type);

        /** The plugin owns cleanup for tools it registers here. */
        void register(Tool tool);
    }
}
