// A Cordis plugin using the same registry as built-in DSH tools.
export const name = 'dsh-java-echo'
export const inject = ['tools']

export function apply(ctx, config) {
  ctx.tools.register({
    name: 'echo',
    description: 'Echo text through a trusted Cordis plugin.',
    parameters: {
      type: 'object', required: ['text'], properties: { text: { type: 'string' } },
      additionalProperties: false,
    },
    output: {
      schema: { type: 'string' },
      render: (_args, value) => [{ type: 'text', text: value }],
    },
    execute: async ({ text }) => (config?.prefix ?? '') + text,
  })
}
