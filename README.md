# QueueGate

QueueGate is a virtual waiting room for limited-capacity events. The Spring Boot API uses Redis for the queue and PostgreSQL for reservations. Nginx serves the React application and routes requests to the API replicas.

Start the Compose stack and open http://localhost:8080.

```sh
docker compose up -d --build --wait
```
