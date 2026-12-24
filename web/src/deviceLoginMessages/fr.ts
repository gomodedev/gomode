// French translations for the shared device login display and approval.

import { formatCountdown, type DeviceLoginMessages } from "../DeviceLogin";

export const deviceLoginMessages: DeviceLoginMessages = {
  starting: "Création du code…",
  instructions:
    "Sur un appareil où vous êtes connecté, scannez le code QR, ou ouvrez cette adresse et saisissez le code de l’appareil.",
  qrCode: "Code QR de l’adresse avec le code de l’appareil",
  pending: "En attente d’approbation…",
  approved: "Connecté.",
  denied: "Connexion refusée.",
  expired: "Ce code a expiré. Créez un nouveau code.",
  error: "La connexion a échoué. Créez un nouveau code.",
  remaining: (seconds) => `Expire dans ${formatCountdown(seconds)}`,
  code: "Code de l’appareil",
  retry: "Réessayer",
  checking: "Vérification du code…",
  tooLong: "Saisissez le code à 12 caractères affiché sur l’autre appareil.",
  approve: "Approuver la connexion",
  warning:
    "Approuvez uniquement un code affiché sur un appareil devant vous que vous souhaitez connecter. N’approuvez jamais un code ou un lien envoyé par quelqu’un d’autre. Cet appareil recevra les autorisations de votre compte.",
  approvalApproved: "Connexion approuvée. Vous pouvez fermer cette page.",
  approvalError: "Impossible de vérifier ou d’approuver ce code. Vérifiez-le à nouveau.",
  approvalExpired: "Ce code a expiré. Créez un nouveau code sur l’appareil à connecter.",
  device: "Navigateur",
  address: "Réseau",
  requested: "Demandé le",
  account: (label) => `Connecté en tant que ${label}.`,
  changeAccount: "Utiliser un autre compte",
  newCode: "Créer un nouveau code",
  checkSignIn: "Vérifier la connexion",
  throttled: (seconds) =>
    seconds === null
      ? "Trop de tentatives. Attendez dix minutes avant de créer un code."
      : `Trop de tentatives. Attendez ${seconds} secondes avant de créer un code.`,
  approvalThrottled: (seconds) =>
    seconds === null
      ? "Trop de tentatives. Attendez dix minutes avant de vérifier le code."
      : `Trop de tentatives. Attendez ${seconds} secondes avant de vérifier le code.`,
  audit: "La connexion n’a pas pu être enregistrée. Créez un nouveau code.",
  approvalAudit: "Votre approbation n’a pas pu être enregistrée. Vérifiez le code avant d’approuver.",
  session: "La session n’a pas pu être créée. Créez un nouveau code.",
  delivery: "La connexion n’a pas pu être confirmée. Vérifiez si ce navigateur est connecté ou créez un nouveau code.",
  approvalDelivery: "Votre décision n’a pas pu être confirmée. Vérifiez le code et l’autre appareil.",
  approvalNetwork: "Impossible de vérifier le code. Vérifiez votre connexion et réessayez.",
  changed: "Votre compte ou la demande a changé. Vérifiez à nouveau le code.",
  decided: "Ce code est en cours de traitement ou déjà utilisé. Vérifiez l’autre appareil.",
  login: "Reconnectez-vous pour vérifier ce code.",
  ineligible: "Ce compte ne peut pas approuver la connexion d’un appareil.",
  disabled: "La connexion par appareil est indisponible.",
  network: "Impossible de créer un code. Vérifiez votre connexion et réessayez.",
};
