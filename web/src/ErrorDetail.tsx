// Collapsed technical detail of a failure, such as a remote's message, bounded so it cannot flood its region.

import { Show } from "solid-js";
import styles from "./ErrorDetail.module.css";

/** Longer detail is cut with "…"; the start of a remote's message carries its cause. */
const MAX_DETAIL_CHARS = 2000;

/** Renders nothing without detail. */
export default function ErrorDetail(props: { detail: string | null | undefined; label: string }) {
  const text = () => {
    const detail = props.detail?.trim() ?? "";
    return detail.length <= MAX_DETAIL_CHARS ? detail : `${detail.slice(0, MAX_DETAIL_CHARS - 1).trimEnd()}…`;
  };
  return (
    <Show when={text()}>
      {(detail) => (
        <details class={styles.detail}>
          <summary>{props.label}</summary>
          <pre>{detail()}</pre>
        </details>
      )}
    </Show>
  );
}
