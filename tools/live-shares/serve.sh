# serve.sh samba|oldsamba|apache|nginx|rclone: serves /srv in the foreground; oldsamba speaks SMB 2.0.2 only.
mkdir -p /mnt/full/files /mnt/full/bodies
chown -R reader: /mnt/full
case $1 in
  samba) exec smbd --foreground --no-process-group --debug-stdout ;;
  oldsamba) exec smbd --foreground --no-process-group --debug-stdout --option='server max protocol=SMB2_02' ;;
  apache) rm -f /run/apache2/httpd.pid; exec httpd -DFOREGROUND ;;
  nginx) mkdir -p /srv/.nginx; exec nginx ;;
  rclone) exec su reader -s /bin/sh -c 'exec rclone serve webdav /srv --addr :8080 --user reader --pass made-up --config /dev/null --copy-links' ;;
esac
