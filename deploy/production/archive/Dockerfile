FROM python:3.11-slim
WORKDIR /archive
RUN pip install --no-cache-dir boto3==1.42.0
COPY s3_archive.py .
ENTRYPOINT ["python", "/archive/s3_archive.py"]
