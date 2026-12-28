// French causes for the shared failure sentences.

import type { ErrorMessages } from "../ErrorMessages";

export const errorMessages: ErrorMessages = {
  errorConflict: "Cela a changé entre-temps. Rechargez et réessayez.",
  errorDetails: "Détails",
  errorDevice: "L’appareil est occupé ou déconnecté.",
  errorForbidden: "Votre compte n’est pas autorisé à le faire.",
  errorInvalidResponse: "Le serveur a envoyé une réponse inattendue.",
  errorLocale: "fr",
  errorNetwork: "Vérifiez votre connexion.",
  errorNotFound: "Le serveur ne l’a pas trouvé.",
  errorOffline: "Le navigateur est hors ligne.",
  errorPermission: "Votre navigateur l’a bloqué. Vérifiez les autorisations du site.",
  errorRateLimited: "Trop de requêtes. Réessayez plus tard.",
  errorRateLimitedFor: "Trop de requêtes. Réessayez dans {wait}.",
  errorRejected: "Le serveur a refusé la requête.",
  errorRequestId: "ID de requête\u00a0: {id}",
  errorServer: "Le serveur a échoué. Réessayez plus tard.",
  errorStorage: "Le stockage du navigateur est indisponible.",
  errorTimeout: "Le serveur n’a pas répondu à temps.",
  errorTooLarge: "La requête est trop volumineuse pour le serveur.",
  errorUnauthorized: "Reconnectez-vous.",
  errorUnavailable: "Le service est indisponible. Réessayez plus tard.",
  errorUnexpected: "Une erreur inattendue s’est produite.",
  errorUnsupported: "Ce navigateur ne le prend pas en charge.",
};
