# Servers for the live share tests: one image, the server named by the container's command.
FROM alpine:3.23
RUN apk add --no-cache samba samba-client apache2 apache2-webdav apache2-utils apr-util-dbm_gdbm nginx nginx-mod-http-dav-ext rclone
COPY smb.conf /etc/samba/smb.conf
COPY apache.conf /etc/apache2/conf.d/shares.conf
COPY nginx.conf /etc/nginx/nginx.conf
COPY serve.sh /serve.sh
RUN adduser -D -H reader \
 && printf 'made-up\nmade-up\n' | smbpasswd -a -s reader \
 && htpasswd -bcm /etc/shares.htpasswd reader made-up \
 && mkdir -p /srv/books /srv/nodelete /mnt/full /var/lib/dav /run/apache2 \
 && ln -s /mnt/full/files /srv/full \
 && chown reader: /srv/books /srv/nodelete /var/lib/dav \
 && sed -i -e 's/^User .*/User reader/' -e 's/^Group .*/Group reader/' -e 's/^Listen .*/Listen 8080/' /etc/apache2/httpd.conf \
 && rm -f /etc/apache2/conf.d/dav.conf
ENTRYPOINT ["sh", "/serve.sh"]
