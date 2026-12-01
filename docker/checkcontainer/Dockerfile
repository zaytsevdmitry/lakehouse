FROM bitnamilegacy/minio:2025.7.23
USER root
COPY init-storage.sh /usr/local/bin/init-storage.sh
RUN chmod +x /usr/local/bin/init-storage.sh
USER 1001

ENV MC_CONFIG_DIR=/tmp/.mc
ENTRYPOINT ["/usr/local/bin/init-storage.sh"]
