ARG PYTHON_IMAGE=python:3.12-slim
FROM ${PYTHON_IMAGE}
USER root
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
COPY server/requirements.txt /app/server/requirements.txt
RUN python -m pip install --no-cache-dir --disable-pip-version-check -r /app/server/requirements.txt \
    && python -m pip check \
    && mkdir -p /data/photos && chown 10001:10001 /data/photos
COPY --chown=10001:10001 server/__init__.py server/app.py server/models.py server/access.py server/schema.sql /app/server/
COPY --chown=10001:10001 server/static/ /app/server/static/
COPY --chown=10001:10001 seed/assets.json seed/inspection-template.json seed/building4-catalog.json /app/seed/
USER 10001:10001
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=5s --start-period=10s --retries=5 \
    CMD ["python","-c","import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/healthz',timeout=3)"]
CMD ["uvicorn","server.app:create_app","--factory","--host","0.0.0.0","--port","8000","--limit-concurrency","32","--timeout-keep-alive","10","--no-access-log"]
