// Spanish translations for the shared device login display and approval.

import { formatCountdown, type DeviceLoginMessages } from "../DeviceLogin";

export const deviceLoginMessages: DeviceLoginMessages = {
  locale: "es",
  starting: "Creando un código…",
  instructions:
    "En un dispositivo con sesión iniciada, escanee el código QR o abra esta dirección e introduzca el código.",
  qrCode: "Código QR de la dirección con el código del dispositivo",
  pending: "Esperando aprobación…",
  approved: "Sesión iniciada",
  denied: "Inicio de sesión denegado",
  expired: "Código caducado. Cree otro.",
  error: "Error al iniciar sesión. Cree otro código.",
  remaining: (seconds) => `Caduca en ${formatCountdown(seconds)}`,
  code: "Código del dispositivo",
  retry: "Reintentar",
  checking: "Comprobando el código…",
  tooLong: "Introduzca el código de 12 caracteres del otro dispositivo.",
  approve: "Aprobar inicio de sesión",
  warning:
    "Apruebe solo un código de un dispositivo que tenga delante y en el que quiera iniciar sesión. Nunca apruebe un código o enlace que le hayan enviado. El dispositivo recibe los permisos de su cuenta.",
  approvalApproved: "Inicio de sesión aprobado. Puede cerrar esta página.",
  approvalError: "No se pudo comprobar o aprobar el código. Compruébelo de nuevo.",
  approvalExpired: "Código caducado. Cree otro en el dispositivo donde quiera iniciar sesión.",
  device: "Navegador",
  address: "Red",
  requested: "Solicitado",
  account: (name) => `Sesión iniciada como ${name}`,
  changeAccount: "Usar otra cuenta",
  newCode: "Código nuevo",
  checkSignIn: "Comprobar inicio de sesión",
  throttled: (wait) => `Demasiados intentos. Espere ${wait ?? "diez minutos"} para crear otro código.`,
  approvalThrottled: (wait) => `Demasiados intentos. Espere ${wait ?? "diez minutos"} para volver a comprobar.`,
  audit: "No se pudo registrar el inicio de sesión. Cree otro código.",
  approvalAudit: "No se pudo registrar la aprobación. Compruebe el código antes de aprobar.",
  session: "No se pudo crear la sesión. Cree otro código.",
  delivery:
    "No se pudo confirmar el inicio de sesión. Compruebe si este navegador ha iniciado sesión o cree otro código.",
  approvalDelivery: "No se pudo confirmar la decisión. Compruebe el código y el otro dispositivo.",
  approvalNetwork: "No se pudo comprobar el código. Compruebe la conexión y reintente.",
  changed: "Cuenta o solicitud cambiada. Compruebe el código de nuevo.",
  decided: "Código en proceso o ya utilizado. Compruebe el otro dispositivo.",
  ineligible: "Esta cuenta no puede aprobar el inicio de sesión en otro dispositivo.",
  disabled: "Inicio de sesión por dispositivo no disponible",
  network: "No se pudo crear un código. Compruebe la conexión.",
};
