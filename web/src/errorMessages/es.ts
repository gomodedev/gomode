// Spanish causes for the shared failure sentences.

import type { ErrorMessages } from "../ErrorMessages";

export const errorMessages: ErrorMessages = {
  errorConflict: "Cambió mientras tanto. Recargue y reintente.",
  errorDetails: "Detalles",
  errorDevice: "Dispositivo ocupado o desconectado.",
  errorForbidden: "Cuenta sin permiso.",
  errorInvalidResponse: "Respuesta inesperada del servidor.",
  errorLocale: "es",
  errorNetwork: "Compruebe la conexión.",
  errorNotFound: "No encontrado en el servidor.",
  errorOffline: "Navegador sin conexión.",
  errorPermission: "Bloqueado por el navegador. Revise los permisos del sitio.",
  errorRateLimited: "Demasiadas solicitudes. Reintente más tarde.",
  errorRateLimitedFor: "Demasiadas solicitudes. Reintente en {wait}.",
  errorRejected: "Rechazado por el servidor.",
  errorRequestId: "ID de solicitud: {id}",
  errorServer: "Error del servidor. Reintente más tarde.",
  errorStorage: "Almacenamiento del navegador no disponible.",
  errorTimeout: "El servidor no respondió a tiempo.",
  errorTooLarge: "Demasiado grande para el servidor.",
  errorUnauthorized: "Vuelva a iniciar sesión.",
  errorUnavailable: "Servicio no disponible. Reintente más tarde.",
  errorUnexpected: "Error inesperado.",
  errorUnsupported: "No compatible con este navegador.",
};
