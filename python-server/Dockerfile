FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    QUANT_HOST=0.0.0.0 \
    QUANT_PORT=8080

WORKDIR /app

# Create non-root user for secure 24/7 VPS execution
RUN adduser --disabled-password --gecos "" quantbot

COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r /app/requirements.txt

COPY src /app/src
COPY server_headless.py /app/server_headless.py
COPY dashboard.py /app/dashboard.py

RUN mkdir -p /app/data && chown -R quantbot:quantbot /app

USER quantbot

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD python -c "import os, urllib.request; port = os.environ.get('QUANT_PORT', '8080'); tok = os.environ.get('QUANT_SERVER_TOKEN', '').strip(); req = urllib.request.Request(f'http://127.0.0.1:{port}/api/remote/health', headers={'X-Quant-Token': tok} if tok else {}); resp = urllib.request.urlopen(req, timeout=4); assert resp.status == 200"

CMD ["python", "server_headless.py"]
