// Spanish causes for the shared failure sentences.

import type { ErrorMessages } from "../ErrorMessages";

export const errorMessages: ErrorMessages = {
  errorConflict: "Cambió mientras tanto. Vuelva a cargar e inténtelo de nuevo.",
  errorDetails: "Detalles",
  errorDevice: "El dispositivo está ocupado o desconectado.",
  errorForbidden: "Su cuenta no tiene permiso para hacerlo.",
  errorInvalidResponse: "El servidor envió una respuesta inesperada.",
  errorLocale: "es",
  errorNetwork: "Compruebe su conexión.",
  errorNotFound: "El servidor no lo encontró.",
  errorOffline: "El navegador está sin conexión.",
  errorPermission: "Su navegador lo bloqueó. Revise los permisos del sitio.",
  errorRateLimited: "Demasiadas solicitudes. Inténtelo más tarde.",
  errorRateLimitedFor: "Demasiadas solicitudes. Inténtelo de nuevo en {wait}.",
  errorRejected: "El servidor rechazó la solicitud.",
  errorRequestId: "ID de solicitud: {id}",
  errorServer: "El servidor falló. Inténtelo más tarde.",
  errorStorage: "El almacenamiento del navegador no está disponible.",
  errorTimeout: "El servidor no respondió a tiempo.",
  errorTooLarge: "La solicitud es demasiado grande para el servidor.",
  errorUnauthorized: "Vuelva a iniciar sesión.",
  errorUnavailable: "El servicio no está disponible. Inténtelo más tarde.",
  errorUnexpected: "Se produjo un error inesperado.",
  errorUnsupported: "Este navegador no lo admite.",
};
