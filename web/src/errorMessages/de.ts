// German causes for the shared failure sentences.

import type { ErrorMessages } from "../ErrorMessages";

export const errorMessages: ErrorMessages = {
  errorConflict: "Es hat sich inzwischen geändert. Neu laden und erneut versuchen.",
  errorDetails: "Details",
  errorDevice: "Das Gerät ist belegt oder getrennt.",
  errorForbidden: "Ihr Konto darf das nicht.",
  errorInvalidResponse: "Der Server hat eine unerwartete Antwort gesendet.",
  errorLocale: "de",
  errorNetwork: "Prüfen Sie Ihre Verbindung.",
  errorNotFound: "Der Server hat es nicht gefunden.",
  errorOffline: "Der Browser ist offline.",
  errorPermission: "Ihr Browser hat es blockiert. Prüfen Sie die Website-Berechtigungen.",
  errorRateLimited: "Zu viele Anfragen. Versuchen Sie es später erneut.",
  errorRateLimitedFor: "Zu viele Anfragen. Versuchen Sie es in {wait} erneut.",
  errorRejected: "Der Server hat die Anfrage abgelehnt.",
  errorRequestId: "Anfrage-ID: {id}",
  errorServer: "Der Server ist fehlgeschlagen. Versuchen Sie es später erneut.",
  errorStorage: "Der Browserspeicher ist nicht verfügbar.",
  errorTimeout: "Der Server hat nicht rechtzeitig geantwortet.",
  errorTooLarge: "Die Anfrage ist zu groß für den Server.",
  errorUnauthorized: "Melden Sie sich erneut an.",
  errorUnavailable: "Der Dienst ist nicht verfügbar. Versuchen Sie es später erneut.",
  errorUnexpected: "Ein unerwarteter Fehler ist aufgetreten.",
  errorUnsupported: "Dieser Browser unterstützt das nicht.",
};
