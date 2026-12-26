FROM --platform=$BUILDPLATFORM golang:1.24-alpine AS build
RUN apk add --no-cache tzdata
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
ARG TARGETOS TARGETARCH
RUN CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH go build -trimpath -ldflags="-s -w" -o /out/notified . && mkdir -p /out/data /out/config

# Nothing runs in this stage, so other processor types build without emulation.
FROM alpine:3.22
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
COPY --from=build /usr/share/zoneinfo /usr/share/zoneinfo
COPY --from=build /out/notified /usr/local/bin/notified
COPY --from=build --chown=1000:1000 /out/data /data
COPY --from=build /out/config /config
ENV NOTIFIED_DATA=/data
USER 1000:1000
VOLUME /data
EXPOSE 8080 8081
HEALTHCHECK --interval=30s --timeout=5s CMD ["notified", "health"]
ENTRYPOINT ["notified"]
