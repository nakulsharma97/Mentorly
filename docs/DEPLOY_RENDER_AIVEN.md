# Render + Aiven Deployment Notes

## Uploaded files

Render's free web-service filesystem is ephemeral. Files stored under `/app/uploads`
can disappear during deploy or instance restart. Use a Render persistent disk mounted
at `/app/uploads`, or migrate uploads to object storage. Configure the application
directory with `APP_FILES_UPLOAD_DIR`; the default is `uploads`.
