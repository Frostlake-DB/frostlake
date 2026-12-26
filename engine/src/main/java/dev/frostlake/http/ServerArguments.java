/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.http;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.persistence.DataDirectory;
import dev.frostlake.persistence.DataDirectoryException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * The arguments {@link DatabaseHttpServer} is started with: {@code [port] [configFile] [--data <dir>]
 * [-f|--file <sqlFile>]}. The configuration is the file's when one is named and the discovered one otherwise, and a port given on the
 * command line wins over the port either names: it is applied once every argument has been read. A configuration
 * that does not set {@code tasks.autostart} starts the scheduler with the server.
 */
final class ServerArguments {

    private static final Logger logger = LoggerFactory.getLogger(ServerArguments.class);

    private static final String DATA = "--data";

    private final EngineConfig config;
    private final String initFile;

    private ServerArguments(final EngineConfig config, final String initFile) {
        this.config = config;
        this.initFile = initFile;
    }

    /**
     * Reads the arguments.
     *
     * @param args the command line
     * @return the configuration to start with and the init file, if any
     * @throws IllegalArgumentException when an option is unknown or lacks its value, the named configuration file
     *     cannot be read, or the data directory {@code --data} names contradicts another setting
     */
    static ServerArguments parse(final String[] args) {
        String configFile = null;
        String initFile = null;
        String port = null;
        String dataDirectory = null;
        int positional = 0;
        for (int i = 0; i < args.length; i++) {
            if ("-f".equals(args[i]) || "--file".equals(args[i])) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("-f/--file requires a file path argument");
                }
                initFile = args[++i];
            } else if (DATA.equals(args[i]) || args[i].startsWith(DATA + "=")) {
                final boolean apart = DATA.equals(args[i]);
                final String named = apart ? i + 1 < args.length ? args[++i] : "" : args[i].substring(DATA.length() + 1);
                if (named.trim().isEmpty()) {
                    throw new IllegalArgumentException(DATA + " requires a directory argument");
                }
                if (dataDirectory != null) {
                    throw new IllegalArgumentException(DATA + " is given twice: " + dataDirectory + " and " + named);
                }
                dataDirectory = named;
            } else if (args[i].startsWith("--")) {
                // Taken for a port that is no number, a mistyped --data would start a server that keeps nothing.
                throw new IllegalArgumentException("unknown option " + args[i]
                    + "; the arguments are [port] [configFile] [--data <dir>] [-f|--file <sqlFile>]");
            } else {
                if (positional == 0) {
                    port = args[i];
                } else if (positional == 1) {
                    configFile = args[i];
                }
                positional++;
            }
        }
        final EngineConfig config = configFile == null ? new EngineConfig() : new EngineConfig(configFile);
        if (configFile != null) {
            logger.info("Configuration loaded from: {}", configFile);
        }
        if (port != null) {
            try {
                config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(Integer.parseInt(port)));
                logger.info("Port overridden via command line: {}", port);
            } catch (final NumberFormatException e) {
                logger.warn("Invalid port number argument, using configured value: {}", config.getHttpPort());
            }
        }
        keepData(config, dataDirectory, configFile);
        scheduleByDefault(config);
        return new ServerArguments(config, initFile);
    }

    /**
     * Gives the configuration the data directory the command line names. The configuration may name the same one; a
     * different one, or a setting a data directory cannot hold beside, is refused rather than passed over.
     *
     * @param config     the configuration the server starts with
     * @param argument   what {@code --data} names, or null
     * @param configFile the configuration file, or null for the discovered configuration
     */
    private static void keepData(final EngineConfig config, final String argument, final String configFile) {
        // A named file stands for the whole configuration and the system properties are not read beside it; a data
        // directory given as one must not go unheard all the same.
        final String property = configFile == null ? null : System.getProperty(EngineConfig.PROP_DATA_DIRECTORY);
        final String named = argument != null ? argument : property;
        if (named == null || named.trim().isEmpty()) {
            return;
        }
        final String spelled = argument != null ? DATA + " " + argument
            : "-D" + EngineConfig.PROP_DATA_DIRECTORY + "=" + property;
        requireSame(spelled, named, EngineConfig.PROP_DATA_DIRECTORY + "=" + config.getDataDirectory(),
            config.getDataDirectory());
        requireSame(spelled, named, "-D" + EngineConfig.PROP_DATA_DIRECTORY + "=" + property, property);
        try {
            DataDirectory.requireNoContradiction(config, spelled, named);
        } catch (final DataDirectoryException contradicted) {
            throw new IllegalArgumentException(contradicted.getMessage(), contradicted);
        }
        config.setProperty(EngineConfig.PROP_DATA_DIRECTORY, named);
    }

    /** Refuses two settings that name different data directories. */
    private static void requireSame(final String spelled, final String named, final String other,
                                    final String otherDirectory) {
        if (otherDirectory == null || otherDirectory.trim().isEmpty()) {
            return;
        }
        final Path one = Path.of(named).toAbsolutePath().normalize();
        if (!one.equals(Path.of(otherDirectory).toAbsolutePath().normalize())) {
            throw new IllegalArgumentException(spelled + " and " + other
                + " contradict each other: they name different directories. Remove one of them.");
        }
    }

    /**
     * The server of its own process runs what is scheduled from its start - the refreshes of the dynamic tables
     * whose target lag is a duration, the started tasks and the started alerts, those a restart restored among
     * them - unless its configuration sets {@code tasks.autostart} itself. Its clients reach it over the wire and
     * cannot start a scheduler; an engine inside an application leaves it to the application.
     *
     * @param config the configuration the server starts with
     */
    private static void scheduleByDefault(final EngineConfig config) {
        if (!config.isTaskSchedulerAutoStartSet()) {
            config.setProperty(EngineConfig.PROP_TASKS_AUTOSTART, "true");
            logger.info("The scheduler starts with the server: dynamic tables refresh on their target lag, and"
                + " started tasks and alerts run on their schedules ({}=false leaves it down)",
                EngineConfig.PROP_TASKS_AUTOSTART);
        }
    }

    /** The configuration the server and its engine start with. */
    EngineConfig config() {
        return config;
    }

    /** The SQL file to run before the server takes requests, or null. */
    String initFile() {
        return initFile;
    }
}
