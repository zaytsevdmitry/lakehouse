FROM spark:3.5.8-scala2.12-java17-ubuntu

ARG YARINA_VERSION

USER root
RUN apt-get update && \
    apt-get install -y --no-install-recommends bash procps groff less curl wget tar unzip  mc && \
    rm -rf /var/lib/apt/lists/*
ADD service.sh /

RUN chown spark:spark /service.sh && chmod +x /service.sh

# AWS CLI
RUN curl -Z -L -O https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip && \
    unzip awscli-exe-linux-x86_64.zip -d /opt/aws_installer && \
    /opt/aws_installer/aws/install && \
    rm awscli-exe-linux-x86_64.zip && \
    rm -rf /opt/aws_installer

# Java 23 for SpringService only
RUN curl -Z -L -O https://download.oracle.com/java/23/archive/jdk-23.0.2_linux-x64_bin.tar.gz && \
    tar xzvf jdk-23.0.2_linux-x64_bin.tar.gz -C /opt/java/ && \
    rm jdk-23.0.2_linux-x64_bin.tar.gz

ENV APP_HOME=/opt/yarina-task-spark-apps
RUN mkdir -p ${APP_HOME}

USER spark




ENV SCALA_VERSION=2.12 \
    SPARK_MAJOR_VERSION=3.5 \
    GUAVA_VERSION=33.6.0-jre \
    SPARK_VERSION=3.5.8 \
    HADOOP_VERSION=3.3.4 \
    ICEBERG_VERSION=1.9.2 \
    AWS_SDK_VERSION=1.12.262 \
    PSQL_CONN_VERSION=42.7.8 \
    LOG_APPENDER_S3_VERSION=5.6.0 \
    JACKSON_ANNOTATIONS_VERSION=2.21 \
    APP_HOME=/opt/yarina-task-spark-apps \
    JAVA_OPTS="--add-exports=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/java.sql=ALL-UNNAMED --add-opens=java.sql/java.sql=ALL-UNNAMED --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/sun.security.action=ALL-UNNAMED --add-opens=java.base/sun.util.calendar=ALL-UNNAMED"


WORKDIR /opt/spark/jars

# remove libs
RUN rm -f guava-*.jar jackson-annotations-*.jar

# add libs
RUN curl -Z -sSLfO https://repo1.maven.org/maven2/org/apache/hadoop/hadoop-aws/${HADOOP_VERSION}/hadoop-aws-${HADOOP_VERSION}.jar \
         -O https://repo1.maven.org/maven2/com/amazonaws/aws-java-sdk-bundle/${AWS_SDK_VERSION}/aws-java-sdk-bundle-${AWS_SDK_VERSION}.jar \
         -O https://repo1.maven.org/maven2/org/postgresql/postgresql/${PSQL_CONN_VERSION}/postgresql-${PSQL_CONN_VERSION}.jar \
         -O https://repo1.maven.org/maven2/org/apache/iceberg/iceberg-spark-runtime-${SPARK_MAJOR_VERSION}_${SCALA_VERSION}/${ICEBERG_VERSION}/iceberg-spark-runtime-${SPARK_MAJOR_VERSION}_${SCALA_VERSION}-${ICEBERG_VERSION}.jar \
         -O https://repo1.maven.org/maven2/com/therealvan/appender-log4j2/${LOG_APPENDER_S3_VERSION}/appender-log4j2-${LOG_APPENDER_S3_VERSION}.jar \
         -O https://repo1.maven.org/maven2/com/therealvan/appender-core/${LOG_APPENDER_S3_VERSION}/appender-core-${LOG_APPENDER_S3_VERSION}.jar \
         -O https://repo1.maven.org/maven2/com/google/guava/guava/${GUAVA_VERSION}/guava-${GUAVA_VERSION}.jar \
         -O https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/${JACKSON_ANNOTATIONS_VERSION}/jackson-annotations-${JACKSON_ANNOTATIONS_VERSION}.jar

ADD yarina-credential-providers-jdbc-${YARINA_VERSION}.jar ./
ADD yarina-credential-providers-spark-${YARINA_VERSION}.jar ./

WORKDIR /tmp

ADD log4j2.properties /opt/spark/conf/

# Prometheus JMX exporter javaagent: exposes the SecurityMetrics of the Spark
# driver/executor JVMs for scraping. The rule config /opt/spark/jmx/security-metrics.yaml
# is mounted from demo/compose/conf_infra/security-metrics.yaml; the -javaagent
# options live in demo/compose/conf_infra/spark-defaults.conf (section 7).
ENV JMX_EXPORTER_VERSION=1.7.0
RUN mkdir -p /opt/spark/jmx && \
    curl -Z -sSLf -o /opt/spark/jmx/jmx_prometheus_javaagent-${JMX_EXPORTER_VERSION}.jar \
        https://github.com/prometheus/jmx_exporter/releases/download/${JMX_EXPORTER_VERSION}/jmx_prometheus_javaagent-${JMX_EXPORTER_VERSION}.jar

LABEL type="yarina=spark" \
      version="yarina-${YARINA_VERSION}_spark-3.5.8" \
      features="spark, aws-s3a, postgres-jdbc, aws-cli"


# Add application
ADD yarina-task-executor-spark-dataset-app-${YARINA_VERSION}-jar-with-dependencies.jar ${APP_HOME}/
ADD yarina-task-executor-spark-dq-app-${YARINA_VERSION}-jar-with-dependencies.jar ${APP_HOME}/
ADD yarina-task-proxy-for-spark-${YARINA_VERSION}-jar-with-dependencies.jar ${APP_HOME}/

EXPOSE 4040 9083

