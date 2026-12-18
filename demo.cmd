@echo off
rem Runs the orchestration CLI. Build first with: mvnw.cmd -q package -DskipTests
java -cp "target\classes;target\lib\*" demo.sdlc.Main %*
