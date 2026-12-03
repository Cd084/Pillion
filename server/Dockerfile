FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY pillion ./pillion
ENV PILLION_DATA=/data
VOLUME /data
EXPOSE 8686
CMD ["uvicorn", "pillion.main:app", "--host", "0.0.0.0", "--port", "8686"]
