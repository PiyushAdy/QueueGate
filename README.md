# QueueGate

QueueGate is a Spring Boot API for managing a waiting room and limited-capacity reservations. PostgreSQL stores inventory and bookings. Redis coordinates queue admission.

The backend requires Java 25 and Maven. Run the backend checks with `mvn -B -f backend/pom.xml verify`. Integration tests use Docker through Testcontainers.

The React client is in `frontend/`. Install its dependencies with `npm --prefix frontend ci` and build it with `npm --prefix frontend run build`.
