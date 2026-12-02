# Two-stage build for CCA
FROM registry.access.redhat.com/ubi9/openjdk-21:latest AS build
USER 0
WORKDIR /workspace
COPY pom.xml ./
COPY src/ src/
# The disclosure policy is packaged into the jar; the app reads min_count and policy_version from it.
COPY policy/disclosure-policy.yaml policy/
RUN mvn --batch-mode --no-transfer-progress clean package

FROM registry.access.redhat.com/ubi9/openjdk-21-runtime:latest
USER 0
WORKDIR /deployments
COPY --from=build --chown=185:0 /workspace/target/app.jar /deployments/app.jar
RUN chmod 0644 /deployments/app.jar && chmod 0755 /deployments
USER 185
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/deployments/app.jar"]