// Setting up an asset-payments chain with the standard ceremony (ADR-056):
// the machine's settings go into the draft, `seal` checks every setting and
// routes it, `join` writes it to the right file, and each operator tunes its
// own node in config/local.yaml. Facts come from the appchain-cli code.

const CLI = 'tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli';

const draft = {
  title: 'New',
  text: 'The coordinator creates the draft with one `custom-plugin` chain that runs `asset-payments`, and gives '
    + 'the machine\'s settings (`machines.asset-payments.*`) and its deposit observer (`observers.*`) with '
    + '`--setting`. Node-local tuning such as `block.min-interval-ms` can go in the draft too.',
  command: './yano.sh appchain new paydemo --chain pay=custom-plugin --answer pay.stateMachine=asset-payments …',
  wires: [{ from: 'coord', to: 'ops', label: 'send `paydemo.draft.yaml`' }],
  cards: { coord: { title: '`paydemo.draft.yaml`', detail: 'chain pay · asset-payments' } },
};

const request = {
  title: 'Request',
  text: 'Each operator creates their node directory and member key and writes a member card. The private key '
    + 'never leaves the node directory.',
  command: './yano.sh appchain request paydemo.draft.yaml',
  wires: [{ from: 'ops', to: 'coord', label: 'send `alice.member`, …' }],
  cards: { ops: { title: 'Key + member card', detail: 'one per operator' } },
};

const SEAL_CHECKS = [
  { label: 'Every setting is one this distribution knows', ok: true },
  { label: 'No secret, node-wide or connector setting is in the draft', ok: true },
  { label: 'Consensus settings are sealed; node-local ones go to every node.yaml', ok: true },
];

const seal = {
  title: 'Seal',
  text: 'With every card beside the draft, `seal` checks each setting and puts it in its place: consensus '
    + 'settings are fixed in the genesis, node-local settings become every node\'s starting value. It prints the '
    + 'chain fingerprint.',
  command: './yano.sh appchain seal paydemo.draft.yaml',
  checks: SEAL_CHECKS,
  wires: [{ from: 'coord', to: 'ops', label: 'send `paydemo.chain`' }],
  cards: { coord: { title: 'Sealed', detail: 'fingerprint a6eb-e2c2-…', tone: 'ok' } },
};

const join = {
  title: 'Join',
  text: 'After comparing the fingerprint and key ids on a call, each operator joins. `join` writes '
    + '`config/consensus.yaml` (the sealed settings) and `config/node.yaml` (ports, peers, paths and the '
    + 'node-local settings), and creates an empty `config/local.yaml`.',
  command: './yano.sh appchain join paydemo.chain',
  cards: { ops: { title: 'Joined', detail: 'config written', tone: 'ok' } },
};

const tune = {
  title: 'Tune',
  text: 'Optionally, each operator tunes their own node in `config/local.yaml`, which wins over `node.yaml`: '
    + 'a chain\'s node-local keys under its item of `yano.app-chain.chains`, and whole-node keys such as '
    + '`execution.parallel.*` directly under `yano.app-chain`. `start` refuses the file if it changes a sealed '
    + 'setting.',
  cards: { ops: { title: '`config/local.yaml`', detail: 'this node only' } },
};

const start = {
  title: 'Start',
  text: 'Each operator starts their node; on a devnet the lead starts first.',
  command: './yano.sh appchain start',
  wires: [{ from: 'ops', to: 'nodes', label: 'start' }],
  cards: { nodes: { title: 'Starting', detail: 'lead first on devnet', tone: 'pending' } },
};

const status = {
  title: 'Status',
  text: '`status` asks every member for the chain\'s height, root and identity. Once every member is online and '
    + 'agrees, the payments ledger is live at height 0.',
  command: './yano.sh appchain status paydemo',
  wires: [{ from: 'nodes', to: 'ops', label: 'members online 3/3' }],
  cards: { nodes: { title: 'Live', detail: 'members agree', tone: 'final' } },
};

export default {
  id: 'payments-setup',
  type: 'steps',
  title: 'Set up a payments chain, step by step',
  intro: 'a coordinator and three operators (alice, bob and carol) set up the `paydemo` application with one '
    + '`asset-payments` chain, `pay`. The “What if” scenario shows a mistyped setting.',
  lanes: [
    { id: 'coord', label: 'Coordinator', note: 'defines the chain', kind: 'actor' },
    { id: 'ops', label: 'Operators', note: 'one machine each', kind: 'member' },
    { id: 'nodes', label: 'Member nodes', note: 'one per operator', kind: 'runtime' },
  ],
  scenarios: [
    { id: 'setup', label: 'Set up', steps: [draft, request, seal, join, tune, start, status] },
    {
      id: 'typo',
      label: 'A mistyped setting',
      summary: '`seal` refuses a setting no node would read, so a typo never reaches a sealed chain.',
      steps: [{
        ...draft,
        text: 'Suppose the coordinator types `pay.block.min-intervl-ms=0` instead of `pay.block.min-interval-ms=0`.',
        cards: { coord: { title: '`paydemo.draft.yaml`', detail: 'one key mistyped', tone: 'pending' } },
      }, request, {
        ...seal,
        text: '`seal` refuses: the setting “is not a setting of this distribution, so no node would read it”, and '
          + 'it suggests the nearest known setting when one is close. The coordinator fixes the draft and seals '
          + 'again; the cards stay valid because the invite code did not change.',
        checks: [{ ...SEAL_CHECKS[0], ok: false, code: 'is not a setting of this distribution' },
          { ...SEAL_CHECKS[1], ok: null }, { ...SEAL_CHECKS[2], ok: null }],
        wires: [],
        cards: { coord: { title: 'Seal refused', detail: 'did you mean …?', tone: 'fail' } },
      }],
    },
  ],
  legend: [
    ['actor', 'coordinator'],
    ['member', 'operators'],
    ['runtime', 'their nodes'],
  ],
  sources: [
    { repo: 'yano-x', path: `${CLI}/SealCommand.java`,
      anchors: ['" setting of this distribution, so no node would read it"', '"; did you mean " + near + "?"',
        'case NODE_LOCAL ->', 'case CONSENSUS ->', 'is a secret;',
        'to the whole node, not one chain; each operator sets yano.app-chain.'] },
    { repo: 'yano-x', path: `${CLI}/NodeConfig.java`,
      anchors: ['node.path("config", "consensus.yaml")', 'node.path("config", "node.yaml")',
        'config/local.yaml changes sealed consensus settings: ', 'chain.nodeSettings().forEach('] },
    { repo: 'yano-x', path: 'docs/appchain/deployment/configure.md',
      anchors: ['choose the `custom-plugin` recipe', 'On a devnet the **lead starts first**'] },
  ],
};
