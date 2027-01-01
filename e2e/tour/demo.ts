// Fills the caic and mddb demo servers with the tour's tasks and launch plan.
import { waitFor } from "./android.ts";

async function request<T>(url: string, body?: object, token?: string): Promise<T> {
  const response = await fetch(url, {
    method: body ? "POST" : "GET",
    headers: { "Content-Type": "application/json", ...(token && { Authorization: `Bearer ${token}` }) },
    body: body && JSON.stringify(body),
  });
  if (!response.ok) throw new Error(`${url}: HTTP ${response.status} ${await response.text()}`);
  return (await response.json()) as T;
}

// caic's fake agent keeps working on the first prompt and finishes the second.
const RUNNING = "Implement rate limiting for API endpoints";
const FINISHED = "Explain light refraction in water with an interactive diagram";

const TASKS = [
  { title: "Draw the onboarding diagram", prompt: FINISHED, harness: "pi", model: "deepseek/deepseek-flash" },
  { title: "Harden the OAuth callback", prompt: RUNNING, harness: "codex", model: "gpt-6.3-astra" },
  { title: "Speed up the test suite", prompt: RUNNING, harness: "antigravity", model: "gemini-4-neon" },
  { title: "Add rate limiting to the API", prompt: FINISHED, harness: "claude", model: "opus-5.6" },
];

interface Task {
  id: string;
  state: string;
}

export async function createTasks(caic: string): Promise<void> {
  const api = `${caic}/api/caic/v2`;
  const [repo] = await request<{ path: string }[]>(`${api}/server/repos`);
  if (!repo) throw new Error("caic lists no repository");
  for (const { title, prompt, harness, model } of TASKS) {
    const { id } = await request<Task>(`${api}/tasks`, {
      initialPrompt: { text: prompt },
      title,
      repos: [{ name: repo.path }],
      harness,
      model,
      effort: "high",
    });
    const state = prompt === RUNNING ? "running" : "waiting";
    await waitFor(`${title} to be ${state}`, async () => {
      const tasks = await request<Task[]>(`${api}/tasks`);
      return tasks.find((task) => task.id === id && task.state === state);
    });
  }
}

export interface Account {
  email: string;
  password: string;
  token: string;
}

export async function createAccount(mddb: string): Promise<Account> {
  const credentials = { email: "alex.morgan@example.com", password: "demo-password-1" };
  const { token } = await request<{ token: string }>(`${mddb}/api/mddb/v1/auth/register`, {
    ...credentials,
    name: "Alex Morgan",
  });
  await request(`${mddb}/api/mddb/v1/auth/settings`, { settings: { theme: "system", language: "en" } }, token);
  return { ...credentials, token };
}

const LAUNCH_PLAN = `Ship the spring release to every workspace by **April 30**.

## Checklist

- [x] Draft the announcement
- [x] Review the accessibility of new dialogs
- [ ] Record the product walkthrough
- [ ] Update the help center

## Milestones

1. Freeze the editor and table features.
2. Run the beta with three partner teams.
3. Publish the release notes.
`;

/** Creates the launch plan and returns its page ID. */
export async function createLaunchPlan(mddb: string, { token }: Account, workspace: string): Promise<string> {
  const nodes = `${mddb}/api/mddb/v1/workspaces/${workspace}/nodes`;
  const { id } = await request<{ id: string }>(
    `${nodes}/0/page/create`,
    { title: "Spring launch plan", content: LAUNCH_PLAN },
    token,
  );
  return id;
}
