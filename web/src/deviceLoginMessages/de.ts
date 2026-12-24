// German translations for the shared device login display and approval.

import { formatCountdown, type DeviceLoginMessages } from "../DeviceLogin";

export const deviceLoginMessages: DeviceLoginMessages = {
  starting: "Code wird erstellt…",
  instructions:
    "Scannen Sie auf einem Gerät, auf dem Sie angemeldet sind, den QR-Code, oder öffnen Sie diese Adresse und geben Sie den Gerätecode ein.",
  qrCode: "QR-Code der Adresse mit dem Gerätecode",
  pending: "Warten auf Genehmigung…",
  approved: "Angemeldet.",
  denied: "Anmeldung abgelehnt.",
  expired: "Dieser Code ist abgelaufen. Erstellen Sie einen neuen Code.",
  error: "Anmeldung fehlgeschlagen. Erstellen Sie einen neuen Code.",
  remaining: (seconds) => `Läuft in ${formatCountdown(seconds)} ab`,
  code: "Gerätecode",
  retry: "Erneut versuchen",
  checking: "Code wird geprüft…",
  tooLong: "Geben Sie den 12-stelligen Code vom anderen Gerät ein.",
  approve: "Anmeldung genehmigen",
  warning:
    "Genehmigen Sie nur einen Code, der auf einem Gerät vor Ihnen angezeigt wird, das Sie anmelden möchten. Genehmigen Sie niemals einen Code oder Link, den jemand anderes gesendet hat. Dieses Gerät erhält die Berechtigungen Ihres Kontos.",
  approvalApproved: "Anmeldung genehmigt. Sie können diese Seite schließen.",
  approvalError: "Dieser Code konnte nicht geprüft oder genehmigt werden. Prüfen Sie ihn erneut.",
  approvalExpired: "Dieser Code ist abgelaufen. Erstellen Sie auf dem anzumeldenden Gerät einen neuen Code.",
  device: "Browser",
  address: "Netzwerk",
  requested: "Angefordert",
  account: (label) => `Angemeldet als ${label}.`,
  changeAccount: "Anderes Konto verwenden",
  newCode: "Neuen Code erstellen",
  checkSignIn: "Anmeldung prüfen",
  throttled: (seconds) =>
    seconds === null
      ? "Zu viele Versuche. Warten Sie zehn Minuten, bevor Sie einen Code erstellen."
      : `Zu viele Versuche. Warten Sie ${seconds} Sekunden, bevor Sie einen Code erstellen.`,
  approvalThrottled: (seconds) =>
    seconds === null
      ? "Zu viele Versuche. Warten Sie zehn Minuten, bevor Sie den Code erneut prüfen."
      : `Zu viele Versuche. Warten Sie ${seconds} Sekunden, bevor Sie den Code erneut prüfen.`,
  audit: "Die Anmeldung konnte nicht protokolliert werden. Erstellen Sie einen neuen Code.",
  approvalAudit: "Ihre Genehmigung konnte nicht protokolliert werden. Prüfen Sie den Code vor dem Genehmigen erneut.",
  session: "Die Sitzung konnte nicht erstellt werden. Erstellen Sie einen neuen Code.",
  delivery:
    "Die Anmeldung konnte nicht bestätigt werden. Prüfen Sie, ob dieser Browser angemeldet ist, oder erstellen Sie einen neuen Code.",
  approvalDelivery: "Ihre Entscheidung konnte nicht bestätigt werden. Prüfen Sie den Code und das andere Gerät.",
  approvalNetwork: "Der Code konnte nicht geprüft werden. Prüfen Sie Ihre Verbindung und versuchen Sie es erneut.",
  changed: "Ihr Konto oder die Anfrage hat sich geändert. Prüfen Sie den Code erneut.",
  decided: "Dieser Code wird verarbeitet oder wurde bereits verwendet. Prüfen Sie das andere Gerät.",
  login: "Melden Sie sich erneut an, um diesen Code zu prüfen.",
  ineligible: "Dieses Konto darf keine Geräteanmeldung genehmigen.",
  disabled: "Die Geräteanmeldung ist nicht verfügbar.",
  network: "Der Code konnte nicht erstellt werden. Prüfen Sie Ihre Verbindung und versuchen Sie es erneut.",
};
