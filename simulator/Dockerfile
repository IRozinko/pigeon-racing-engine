# Timer simulator. Build context is the repository root:
#   docker build -f simulator/Dockerfile .
FROM python:3.12-slim

WORKDIR /app
COPY simulator/simulator.py /app/simulator.py
COPY scripts/verify_scenario.py /app/verify_scenario.py

ENV PYTHONUNBUFFERED=1
USER nobody

CMD ["python", "/app/simulator.py"]
