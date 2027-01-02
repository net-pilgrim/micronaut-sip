FROM gradle:jdk25 AS builder

WORKDIR /workspace
COPY . .
RUN ./gradlew :sip-app:shadowJar --no-daemon

FROM eclipse-temurin:25-jre

RUN apt-get update && apt-get install -y --no-install-recommends libsctp1 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 app && useradd -u 10001 -g 10001 -m -d /home/app app \
    && mkdir -p /home/app/build/storage/mailbox /home/app/build/storage/media /tmp/mailbox \
    && chown -R 10001:10001 /home/app /tmp/mailbox

WORKDIR /home/app
COPY --from=builder --chown=10001:10001 /workspace/demo/sip-app/build/libs/sip-app-*-all.jar /home/app/application.jar

USER 10001:10001

EXPOSE 5060/udp 5060/tcp 8080/tcp

ENTRYPOINT ["java", "-Djava.net.preferIPv4Stack=true", "-jar", "/home/app/application.jar"]
