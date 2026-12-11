FROM python:3.11-slim
WORKDIR /app
COPY services/stub-tongyan-algo/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY services/is3-analysis-worker/app/ ./app/
COPY services/stub-tongyan-algo/app/ ./compatibility/
RUN mkdir -p /var/lib/is3-pro && chown 65532:65532 /var/lib/is3-pro
ENV IS3_ANALYSIS_COMPATIBILITY=true IS3_PRO_STATE_DIR=/var/lib/is3-pro
USER 65532
EXPOSE 8081
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8081"]
