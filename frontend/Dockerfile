FROM node:22-bookworm-slim AS build

WORKDIR /app

# NODE_ENV must NOT be "production" in the build stage: npm omits
# devDependencies when it is set, and vite plus its React/compression plugins
# live in devDependencies. With NODE_ENV=production here the install "succeeds"
# but node_modules/vite is absent and `npm run build` dies with
# "'vite' is not recognized". The nginx runtime stage below still sets it.
COPY package*.json ./

RUN npm ci --no-audit --no-fund

COPY . .

# Build-time configuration. Vite inlines import.meta.env.VITE_* at build time,
# so every value the SPA reads must be declared here or the bundle silently
# ships with an empty string (the docker-compose build previously passed
# VITE_RAZORPAY_KEY_ID / VITE_STRIPE_PUBLISHABLE_KEY as unused build args, so
# checkout and Sentry were dead in that deployment).
ARG VITE_API_BASE_URL=
ARG VITE_APP_ENV=production
ARG VITE_RAZORPAY_KEY_ID=
ARG VITE_STRIPE_PUBLISHABLE_KEY=
ARG VITE_SENTRY_DSN=
ARG VITE_ENABLE_MONITORING=
ARG VITE_MONITORING_ENDPOINT=

ENV VITE_API_BASE_URL=${VITE_API_BASE_URL} \
    VITE_APP_ENV=${VITE_APP_ENV} \
    VITE_RAZORPAY_KEY_ID=${VITE_RAZORPAY_KEY_ID} \
    VITE_STRIPE_PUBLISHABLE_KEY=${VITE_STRIPE_PUBLISHABLE_KEY} \
    VITE_SENTRY_DSN=${VITE_SENTRY_DSN} \
    VITE_ENABLE_MONITORING=${VITE_ENABLE_MONITORING} \
    VITE_MONITORING_ENDPOINT=${VITE_MONITORING_ENDPOINT}

RUN npm run build

FROM nginx:1.27-alpine

ENV NODE_ENV=production

# openssl is required by docker-entrypoint.sh to bootstrap a temporary
# self-signed certificate on first boot (before Let's Encrypt provisioning).
RUN apk add --no-cache openssl

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY docker-entrypoint.sh /docker-entrypoint.sh
RUN chmod +x /docker-entrypoint.sh
COPY --from=build /app/dist /usr/share/nginx/html

EXPOSE 80

ENTRYPOINT ["/docker-entrypoint.sh"]
