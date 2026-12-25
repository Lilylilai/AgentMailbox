#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
compile() {
    if command -v javac >/dev/null 2>&1; then
        javac --release 17 "$@"
    else
        # Some runtime images include jdk.compiler without javac or the release symbol archive.
        java -m jdk.compiler/com.sun.tools.javac.Main -source 17 -target 17 "$@"
    fi
}
compile -encoding UTF-8 -d "$classes" app/src/main/java/org/agentmailbox/app/core/*.java tools/CoreTest.java tools/TransportTest.java tools/TestDirectory.java tools/AdminTest.java tools/ProtocolTest.java tools/AlbumTest.java tools/LoopbackTest.java tools/LifetimeTest.java tools/DiscoveryTest.java tools/OAuthTest.java tools/TypographyTest.java tools/LetterTest.java
java -ea -cp "$classes" org.agentmailbox.app.core.CoreTest
java -ea -cp "$classes" org.agentmailbox.app.core.TransportTest "$@"
java -ea -cp "$classes" org.agentmailbox.app.core.AdminTest
java -ea -cp "$classes" org.agentmailbox.app.core.ProtocolTest
java -ea -cp "$classes" org.agentmailbox.app.core.AlbumTest
java -ea -cp "$classes" org.agentmailbox.app.core.LoopbackTest
java -ea -cp "$classes" org.agentmailbox.app.core.LifetimeTest
java -ea -cp "$classes" org.agentmailbox.app.core.OAuthTest
java -ea -cp "$classes" org.agentmailbox.app.core.DiscoveryTest
java -ea -cp "$classes" org.agentmailbox.app.core.TypographyTest
java -ea -cp "$classes" org.agentmailbox.app.core.LetterTest
