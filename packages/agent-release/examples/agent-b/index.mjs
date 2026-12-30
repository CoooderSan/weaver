import ansiRegex from 'ansi-regex';

export default function create({ defineExtension, defineTool }) {
  return defineExtension({
    name: 'color-example',
    tools: [defineTool({
      name: 'color_count',
      description: 'Count ANSI escape sequences and identify the loaded regex implementation.',
      parameters: { type: 'object', properties: { text: { type: 'string' } }, required: ['text'], additionalProperties: false },
      async execute({ text }) {
        const pattern = ansiRegex();
        const result = { count: (text.match(pattern) ?? []).length, patternLength: pattern.source.length };
        return { content: [{ type: 'text', text: JSON.stringify(result) }] };
      },
    })],
  });
}
