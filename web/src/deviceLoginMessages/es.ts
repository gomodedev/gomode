// Spanish translations for the shared device login display and approval.

import { formatCountdown, type DeviceLoginMessages } from "../DeviceLogin";

export const deviceLoginMessages: DeviceLoginMessages = {
  starting: "Creando un código…",
  instructions:
    "En un dispositivo donde ya haya iniciado sesión, escanee el código QR, o abra esta dirección e introduzca el código del dispositivo.",
  qrCode: "Código QR de la dirección con el código del dispositivo",
  pending: "Esperando aprobación…",
  approved: "Sesión iniciada.",
  denied: "Inicio de sesión denegado.",
  expired: "Este código ha caducado. Cree un código nuevo.",
  error: "Error al iniciar sesión. Cree un código nuevo.",
  remaining: (seconds) => `Caduca en ${formatCountdown(seconds)}`,
  code: "Código del dispositivo",
  retry: "Reintentar",
  checking: "Comprobando el código…",
  tooLong: "Introduzca el código de 12 caracteres que aparece en el otro dispositivo.",
  approve: "Aprobar inicio de sesión",
  warning:
    "Apruebe solo un código que aparezca en un dispositivo que tenga delante y en el que quiera iniciar sesión. Nunca apruebe un código o enlace enviado por otra persona. Este dispositivo recibirá los permisos de su cuenta.",
  approvalApproved: "Inicio de sesión aprobado. Puede cerrar esta página.",
  approvalError: "No se pudo comprobar o aprobar este código. Compruébelo de nuevo.",
  approvalExpired: "Este código ha caducado. Cree un código nuevo en el dispositivo donde quiera iniciar sesión.",
  device: "Navegador",
  address: "Red",
  requested: "Solicitado",
  account: (label) => `Sesión iniciada como ${label}.`,
  changeAccount: "Usar otra cuenta",
  newCode: "Crear un código nuevo",
  checkSignIn: "Comprobar inicio de sesión",
  throttled: (seconds) =>
    seconds === null
      ? "Demasiados intentos. Espere diez minutos antes de crear un código."
      : `Demasiados intentos. Espere ${seconds} segundos antes de crear un código.`,
  approvalThrottled: (seconds) =>
    seconds === null
      ? "Demasiados intentos. Espere diez minutos antes de comprobar el código."
      : `Demasiados intentos. Espere ${seconds} segundos antes de comprobar el código.`,
  audit: "No se pudo registrar el inicio de sesión. Cree un código nuevo.",
  approvalAudit: "No se pudo registrar su aprobación. Compruebe el código antes de aprobar.",
  session: "No se pudo crear la sesión. Cree un código nuevo.",
  delivery:
    "No se pudo confirmar el inicio de sesión. Compruebe si este navegador ha iniciado sesión o cree un código nuevo.",
  approvalDelivery: "No se pudo confirmar su decisión. Compruebe el código y el otro dispositivo.",
  approvalNetwork: "No se pudo comprobar el código. Compruebe su conexión e inténtelo de nuevo.",
  changed: "Su cuenta o la solicitud ha cambiado. Compruebe el código de nuevo.",
  decided: "Este código se está procesando o ya se ha utilizado. Compruebe el otro dispositivo.",
  login: "Inicie sesión de nuevo para comprobar este código.",
  ineligible: "Esta cuenta no puede aprobar el inicio de sesión en otro dispositivo.",
  disabled: "El inicio de sesión por dispositivo no está disponible.",
  network: "No se pudo crear un código. Compruebe su conexión e inténtelo de nuevo.",
};
