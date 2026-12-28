import { AskResponse } from '../models/chat.models';

// Reads the answer stream from chat-service. Calls back for each status, token, and the final answer.
export async function streamAnswer(
  body: { 
    githubOwner: string; 
    repoName: string; 
    question: string 
  },
  handlers: {
    onStatus: (message: string) => void;
    onToken: (text: string) => void;
    onDone: (answer: AskResponse) => void;
    onError: (message: string) => void;
  },
): Promise<void> {
  const res = await fetch('/api/chat/ask/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
    credentials: 'include',
  });
  if (!res.ok || !res.body) {
    handlers.onError('The answer could not start (status ' + res.status + ').');
    return;
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });

    // Each event ends with a blank line. Keep any unfinished event for the next read.
    let end: number;
    while ((end = buffer.indexOf('\n\n')) !== -1) {
      const block = buffer.slice(0, end);
      buffer = buffer.slice(end + 2);
      handleBlock(block, handlers);
    }
  }
}

// Reads one event: its name, and its JSON data (which may span several "data:" lines).
function handleBlock(block: string, h: Parameters<typeof streamAnswer>[1]): void {
  let name = 'message';
  const dataLines: string[] = [];
  for (const line of block.split('\n')) {
    if (line.startsWith('event:')) name = line.slice(6).trim();
    if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
  }
  if (dataLines.length === 0) return;
  const data = JSON.parse(dataLines.join('\n'));

  if (name === 'status') h.onStatus(data.message);
  else if (name === 'token') h.onToken(data.text);
  else if (name === 'done') h.onDone(data as AskResponse);
  else if (name === 'error') h.onError(data.message);
}