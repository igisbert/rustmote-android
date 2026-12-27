# Rustmote Android

App Android complementaria de Rustmote (mando a distancia para tu PC en la red local). Es un cascarón fino: la interfaz del mando es la web que sirve el PC dentro de una WebView, y lo nativo aporta el emparejamiento por QR, el envío desde el menú Compartir y la recepción de archivos en segundo plano por WiFi.

## Uso

1. Abre Rustmote en el PC y ve a la página del servidor (pestaña Conexión).
2. En el móvil, abre la app y escanea el código QR que muestra.
3. Empieza a usar el mando. Sin emparejar también puedes escribir manualmente host, puerto y token.

## Funciones

- Mando completo en pantalla completa (ratón, teclado, media, pantalla…).
- Enviar archivos al PC desde el menú Compartir de cualquier app.
- Recibir archivos del PC: como aviso con botón "Recibir todo" o automáticamente si lo activas en Ajustes (dentro del mando).
- Solo funciona en tu WiFi local: en datos móviles no busca al PC.
- HTTPS opcional: si el servidor tiene HTTPS activado, instala su certificado CA en el móvil antes de escanear el QR.

## Batería

En Android puro/Pixel/Nothing no suele hacer falta nada. Si el fabricante cierra la app en segundo plano (habitual en Xiaomi, Samsung, Realme…), activa "Permitir uso en segundo plano" en los ajustes de la app y permite también el inicio automático en los ajustes del fabricante.
