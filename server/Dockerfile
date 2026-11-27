FROM python:3.12-alpine
# Time zone data, so rule times follow the "timezone" in config.json.
RUN apk add --no-cache tzdata && mkdir /data && chown nobody /data
WORKDIR /app
COPY server.py index.html ./
USER nobody
EXPOSE 8080
CMD ["python", "-u", "server.py"]
