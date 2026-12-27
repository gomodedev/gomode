// Spanish causes for the shared failure sentences.

import type { ErrorMessages } from "../ErrorMessages";

export const errorMessages: ErrorMessages = {
  errorConflict: "Cambió mientras tanto. Vuelva a cargar e inténtelo de nuevo.",
  errorDetails: "Detalles",
  errorDevice: "El dispositivo está ocupado o desconectado.",
  errorForbidden: "Su cuenta no tiene permiso para hacerlo.",
  errorInvalidResponse: "El servidor envió una respuesta inesperada.",
  errorNetwork: "Compruebe su conexión.",
  errorNotFound: "El servidor no lo encontró.",
  errorPermission: "Su navegador lo bloqueó. Revise los permisos del sitio.",
  errorRateLimited: "Demasiadas solicitudes. Inténtelo más tarde.",
  errorRateLimitedFor: "Demasiadas solicitudes. Inténtelo de nuevo en {seconds} s.",
  errorRejected: "El servidor rechazó la solicitud.",
  errorServer: "El servidor falló. Inténtelo más tarde.",
  errorStorage: "El almacenamiento del navegador no está disponible.",
  errorTimeout: "El servidor no respondió a tiempo.",
  errorUnauthorized: "Vuelva a iniciar sesión.",
  errorUnavailable: "El servicio no está disponible. Inténtelo más tarde.",
  errorUnexpected: "Se produjo un error inesperado.",
  errorUnsupported: "Este navegador no lo admite.",
};
