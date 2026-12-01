FROM nginx:1.29-alpine
COPY dist /usr/share/nginx/html
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY docker-entrypoint.sh /weaver-entrypoint.sh
RUN chmod 0755 /weaver-entrypoint.sh
EXPOSE 8080
ENTRYPOINT ["/weaver-entrypoint.sh"]
