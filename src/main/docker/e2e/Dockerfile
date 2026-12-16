# Runtime-only image for keto-e2e.sh: the war is built on the host (./gradlew -Pprod bootWar -x webpack -x yarn_install),
# so the e2e does not need the multi-stage build (JDK image, node, yarn). Same start command as the root Dockerfile.
FROM eclipse-temurin:17-jre
ENV LIQUIBASE_ANALYTICS_ENABLED=false
COPY app.war /app.war
COPY etc /mp-includes
EXPOSE 8080
CMD java $JAVA_OPTS -Djava.security.egd=file:/dev/./urandom --add-modules java.se \
    --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED \
    --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens java.management/sun.management=ALL-UNNAMED --add-opens jdk.management/com.sun.management.internal=ALL-UNNAMED \
    -cp /mp-includes:/app.war org.springframework.boot.loader.WarLauncher
