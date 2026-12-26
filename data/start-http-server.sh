#!/bin/bash

# Frostlake SQL Engine - HTTP Server Startup Script
#
# Usage: ./start-http-server.sh [PORT] [--data <dir>] [-f <sql_file>] [--file <sql_file>]
#
# Options:
#   PORT              Port to listen on (default: 18082)
#   --data DIR        Keep the data in DIR, across restarts (see docs/persistence.md); made where it is missing,
#                     and relative to the directory the script is called from. Without it the data ends with the
#                     server
#   -f, --file FILE   SQL file to execute on startup before accepting connections
#
# Environment:
#   FROSTLAKE_JAVA_OPTS   JVM options added after the script's own, so one given here wins
#                         (-Xmx16g, -XX:-ExitOnOutOfMemoryError, -Dtasks.autostart=false, ...)
#
# The server runs what is scheduled from its start: dynamic tables refresh on their target lag, and
# started tasks and alerts run on their schedules. -Dtasks.autostart=false leaves the scheduler down
# until a task or an alert is resumed (see docs/http-api.md, "Scheduled work").
#
# Exit status 3: the server ran out of memory, or lost a listener to another Error, and could no
# longer serve (see docs/http-api.md, "Running out of memory").

set -e

CALLER_DIR="$PWD"

# This script lives in frostlake/data/; run Maven against the engine module (../engine).
SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
cd "$SCRIPT_DIR/../engine"

PORT="18082"
INIT_FILE=""
DATA_DIR=""

# Parse arguments
while [[ $# -gt 0 ]]; do
    case "$1" in
        -f|--file)
            if [[ -z "$2" ]]; then
                echo "Error: -f/--file requires a file path argument"
                exit 1
            fi
            INIT_FILE="$2"
            shift 2
            ;;
        --data|--data=*)
            if [[ -n "$DATA_DIR" ]]; then
                echo "Error: --data is given twice"
                exit 1
            fi
            if [[ "$1" == --data ]]; then
                DATA_DIR="${2:-}"
                shift
            else
                DATA_DIR="${1#--data=}"
            fi
            if [[ -z "$DATA_DIR" || "$DATA_DIR" == -* ]]; then
                echo "Error: --data requires a directory argument"
                exit 1
            fi
            [[ "$DATA_DIR" == /* ]] || DATA_DIR="$CALLER_DIR/$DATA_DIR"
            shift
            ;;
        -*)
            echo "Unknown option: $1"
            echo "Usage: $0 [PORT] [--data <dir>] [-f <sql_file>]"
            exit 1
            ;;
        *)
            PORT="$1"
            shift
            ;;
    esac
done

# Validate init file if specified
if [[ -n "$INIT_FILE" ]]; then
    if [[ ! -f "$INIT_FILE" ]]; then
        echo "Error: SQL file not found: $INIT_FILE"
        exit 1
    fi
fi

echo "==============================================="
echo "Frostlake SQL Engine - HTTP Server"
echo "==============================================="
echo ""

# Check if Maven is installed
if ! command -v mvn &> /dev/null; then
    echo "Error: Maven is not installed"
    exit 1
fi

# Build the engine if needed
if [ ! -d "target/classes" ]; then
    echo "Building project..."
    mvn compile -q
    if [ $? -ne 0 ]; then
        echo "Build failed"
        exit 1
    fi
    echo ""
fi

# Check port availability before starting
if lsof -Pi ":$PORT" -sTCP:LISTEN -t >/dev/null 2>&1 || ss -tlnp "sport = :$PORT" 2>/dev/null | grep -q LISTEN; then
    echo "Error: port $PORT is already in use"
    echo "Stop the existing process first, or specify a different port:"
    echo "  $0 <port> [options]"
    exit 1
fi

echo "Starting server on port $PORT..."
if [[ -n "$INIT_FILE" ]]; then
    echo "Init file: $INIT_FILE"
fi
if [[ -n "$DATA_DIR" ]]; then
    echo "Data directory: $DATA_DIR"
fi
echo ""
echo "API Endpoints:"
echo "  POST http://localhost:$PORT/api/execute  - Execute SQL"
echo "  GET  http://localhost:$PORT/api/health   - Health check"
echo "  GET  http://localhost:$PORT/api/sessions - Session info"
echo "  POST http://localhost:$PORT/api/sessions - Start a session"
echo "  DELETE http://localhost:$PORT/api/sessions/{id} - Release a session"
echo ""
echo "Press Ctrl+C to stop the server"
echo ""

# Set JVM memory limit to 8GB; TCP no-delay keeps kept-alive clients from waiting ~40 ms per response
# (the server also sets it itself when the launcher has not).
# A JVM that runs out of memory ends, with exit status 3, instead of going on with whatever thread the
# failed allocation took - a server that only looks alive. FROSTLAKE_JAVA_OPTS="-XX:-ExitOnOutOfMemoryError"
# has a statement that runs out of memory fail alone instead.
export MAVEN_OPTS="-Xmx8g -XX:+ExitOnOutOfMemoryError -Dsun.net.httpserver.nodelay=true ${FROSTLAKE_JAVA_OPTS:-}"

# Build exec args
EXEC_ARGS="$PORT"
if [[ -n "$INIT_FILE" ]]; then
    EXEC_ARGS="$EXEC_ARGS --file $INIT_FILE"
fi
if [[ -n "$DATA_DIR" ]]; then
    EXEC_ARGS="$EXEC_ARGS --data \"$DATA_DIR\""
fi

# Start the server in this process's place, so that a signal sent to the script stops the server
exec mvn exec:java \
    -Dexec.mainClass="dev.frostlake.http.DatabaseHttpServer" \
    -Dexec.args="$EXEC_ARGS" \
    -Dexec.cleanupDaemonThreads=false
