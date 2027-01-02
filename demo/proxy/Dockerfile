FROM alpine:3.21

RUN apk add --no-cache kamailio kamailio-db kamailio-json kamailio-utils

COPY kamailio.cfg /etc/kamailio/kamailio.cfg

EXPOSE 5080/udp 5080/tcp

# Run Kamailio in foreground with log output to stderr
ENTRYPOINT ["kamailio", "-DD", "-E", "-f", "/etc/kamailio/kamailio.cfg"]
