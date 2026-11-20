"""Run against a local BridgeApp: python check_interactions.py [ws://127.0.0.1:18999].
Uses synthetic decks and isolated matches; requires aiohttp. Never connects to production.
"""
import asyncio
import json
import sys
import time
import uuid
from collections import deque
import aiohttp


class Client:
    def __init__(self, socket):
        self.socket = socket
        self.latest = None
        self.changed = asyncio.Event()
        self.acks = {}
        self.history = deque(maxlen=1000)
        self.seq = 0
        self.sent = []
        self.previews = {}
        self.reader = asyncio.create_task(self.read())

    async def read(self):
        async for message in self.socket:
            if message.type != aiohttp.WSMsgType.TEXT:
                continue
            data = json.loads(message.data)
            if data.get('status') == 'commandAck':
                future = self.acks.get(data['commandId'])
                if future and not future.done():
                    future.set_result(data)
            elif data.get('status') == 'castPreview':
                self.previews[(data['requestId'], data['cardId'])] = data
                self.changed.set()
            elif data.get('players'):
                self.latest = data
                self.history.append(data)
                self.changed.set()

    async def wait(self, predicate, timeout=12):
        until = time.monotonic() + timeout
        while True:
            self.changed.clear()
            if self.latest and predicate(self.latest):
                return self.latest
            left = until - time.monotonic()
            if left <= 0:
                raise AssertionError('Timed out: ' + json.dumps(self.latest, ensure_ascii=False)[:1800])
            await asyncio.wait_for(self.changed.wait(), left)

    async def packet(self, packet):
        future = asyncio.get_running_loop().create_future()
        self.acks[packet['commandId']] = future
        self.sent.append(packet)
        await self.socket.send_json(packet)
        return await asyncio.wait_for(future, 8)

    async def act(self, action, **values):
        game = await self.wait(lambda g: g.get('interaction', {}).get('ready'))
        self.seq += 1
        packet = dict(id=action, commandId='regression:' + str(self.seq),
                      requestId=game['interaction']['requestId'], stateVersion=game['stateVersion'], **values)
        result = await self.packet(packet)
        assert result['outcome'] == 'accepted', (action, values, result, game['interaction'])
        return packet

    async def advance(self):
        game = await self.wait(lambda g: g.get('interaction', {}).get('ready'))
        request = game['interaction']
        previous = request['requestId']
        if game.get('decision'):
            d = game['decision']
            options = d.get('options', [])
            if d['type'] == 'input':
                await self.act('decide', reqId=d['reqId'], value=d.get('value') or '0', picks=[])
            else:
                count = max(1, d.get('min', 1))
                await self.act('decide', reqId=d['reqId'], picks=[o['idx'] for o in options[:count]])
        elif request['kind'] == 'mulliganBottom' and not request['canConfirm']:
            selected = set(request['selectedCardIds'])
            await self.act('select', cardId=next(c for c in request['legalCardIds'] if c not in selected))
        elif request['canConfirm']:
            await self.act('pass')
        else:
            raise AssertionError(('Unrecognized input', request))
        await self.wait(lambda g: g['interaction'].get('requestId') != previous)

    async def ready_to_cast(self, spell, lands):
        for _ in range(400):
            game = await self.wait(lambda g: g.get('interaction', {}).get('ready'))
            request = game['interaction']
            if request['kind'] == 'priority' and game['turn'] == game['you'] and game['step'] in ('MAIN1', 'MAIN2'):
                me = next(p for p in game['players'] if p['id'] == game['you'])
                available = set(request['playableCardIds'])
                field_lands = [c for c in me['battlefield'] if 'Land' in c['types'] and not c['tapped']]
                hand_lands = [c for c in game['hand'] if 'Land' in c['types'] and c['fid'] in available]
                if len(field_lands) < lands and hand_lands:
                    previous = request['requestId']
                    packet = await self.act('play', cardId=hand_lands[0]['fid'])
                    await self.wait(lambda g: g['interaction'].get('requestId') != previous)
                    # Retrying the same command after state changes returns its saved result.
                    duplicate = await self.packet(packet)
                    assert duplicate['outcome'] == 'accepted', duplicate
                    self.seq += 1
                    stale = dict(packet, commandId='regression:' + str(self.seq))
                    assert (await self.packet(stale))['outcome'] == 'rejected'
                    continue
                cards = [c for c in game['hand'] if c['name'] == spell and c['fid'] in available]
                if len(field_lands) >= lands and cards:
                    return cards[0]
            await self.advance()
        raise AssertionError('Never reached castable spell')

    async def wait_cast(self, fid):
        return await self.wait(lambda g: any(c['fid'] == fid for c in g.get('stack', []))
            or any(c['fid'] == fid for p in g['players'] for c in p['battlefield']), timeout=8)

    async def settle(self):
        # Tear down while the human is parked at a prompt, after all spell/AI work.
        for _ in range(50):
            game = await self.wait(lambda g: g.get('interaction', {}).get('ready'))
            if (game['interaction']['kind'] == 'priority' and not game['stack']
                    and game['turn'] == game['you'] and game['step'] in ('MAIN1', 'MAIN2')):
                return
            await self.advance()
        raise AssertionError('Did not settle after casting')


async def run_case(session, endpoint, mode, spell='Grizzly Bears', land='Forest', lands=2):
    async with session.ws_connect(endpoint) as socket:
        client = Client(socket)
        try:
            await socket.send_json({'id': 'newgame', 'deck': f'Deck\n32 {land}\n28 {spell}'})
            await socket.send_json({'id': 'policy', 'autoPay': 'manual' if mode == 'manual' else 'automatic',
                                    'control': 'locked' if mode == 'fullControl' else 'off', 'passMode': 'none'})
            card = await client.ready_to_cast(spell, lands)
            preview = None
            if mode == 'automatic' and spell == 'Grizzly Bears':
                before = client.latest
                request_id = before['interaction']['requestId']
                sequence = before.get('presentation', {}).get('sequence', 0)
                await socket.send_json(dict(id='previewCast', requestId=request_id, cardId=card['fid']))
                await client.wait(lambda g: (request_id, card['fid']) in client.previews)
                preview = client.previews[(request_id, card['fid'])]
                assert preview['available'] and len(preview['sourceCardIds']) == lands, preview
                assert client.latest['interaction']['requestId'] == request_id, 'Forecast advanced the rules'
                assert client.latest['hand'] == before['hand'], 'Forecast changed the hand'
                assert client.latest['players'] == before['players'], 'Forecast tapped or spent resources'
            await client.act('play', cardId=card['fid'])
            if spell == 'Lightning Bolt':
                game = await client.wait(lambda g: g['interaction'].get('kind') == 'chooseTarget' and g['interaction'].get('ready'))
                opponent = next(p['id'] for p in game['players'] if p['id'] != game['you'])
                assert opponent in game['interaction']['selectablePlayerIds'], game['interaction']
                packet = await client.act('selectPlayer', player=opponent)
                assert (await client.packet(packet))['outcome'] == 'accepted'
            if mode in ('manual', 'fullControl'):
                game = await client.wait(lambda g: g['interaction'].get('kind') == 'payMana' and g['interaction'].get('ready'))
                assert game['interaction']['paymentPreview']['sourceCardIds']
                payment_id = game['interaction']['requestId']
                await asyncio.sleep(.4)
                assert client.latest['interaction']['requestId'] == payment_id, 'Manual/full-control payment auto-advanced'
                if mode == 'manual':
                    await client.act('cancel')
                    await client.wait(lambda g: g['interaction'].get('kind') == 'priority' and g['interaction'].get('ready')
                                      and any(c['fid'] == card['fid'] for c in g['hand']))
                    await socket.send_json({'id': 'policy', 'autoPay': 'automatic'})
                    await client.wait(lambda g: g['interaction'].get('policy', {}).get('autoPay') == 'automatic')
                    card = await client.ready_to_cast(spell, lands)
                    await client.act('play', cardId=card['fid'])
                else:
                    await client.act('pass')
            game = await client.wait_cast(card['fid'])
            if preview:
                taps = {e['card']['fid'] for e in game['presentation']['events']
                        if e['kind'] == 'tap' and e['sequence'] > sequence}
                assert taps == set(preview['sourceCardIds']), ('Forecast differed from payment', taps, preview)
            payments = [g['interaction'] for g in client.history if g['interaction'].get('kind') == 'payMana' and 'paymentPreview' in g['interaction']]
            assert payments, 'No typed payment observed'
            assert any(p['paymentPreview']['canAutoPay'] for p in payments)
            if mode == 'automatic':
                assert any(p['paymentPreview']['safeToAutomate'] for p in payments), payments
                pay_requests = {p['requestId'] for p in payments}
                assert not any(m['id'] == 'pass' and m['requestId'] in pay_requests for m in client.sent)
            await client.settle()
            print(json.dumps({'case': mode, 'spell': spell, 'result': 'PASS', 'commands': len(client.sent),
                              'paymentRequests': len({p['requestId'] for p in payments})}, ensure_ascii=False), flush=True)
        finally:
            client.reader.cancel()
            await asyncio.gather(client.reader, return_exceptions=True)


async def unpaid_case(session, endpoint):
    async with session.ws_connect(endpoint) as socket:
        client = Client(socket)
        try:
            await socket.send_json({'id': 'newgame', 'deck': 'Deck\n32 Forest\n28 Grizzly Bears'})
            card = await client.ready_to_cast('Grizzly Bears', 0)
            for attempt in range(2):
                await client.act('play', cardId=card['fid'])
                game = await client.wait(lambda g: g['interaction']['kind'] == 'payMana' and g['interaction']['ready'])
                request = game['interaction']
                assert not request['paymentPreview']['canAutoPay'], request
                assert not request['canConfirm'], request
                await asyncio.sleep(.35)
                assert client.latest['interaction']['requestId'] == request['requestId'], 'Unpaid cast advanced'
                await client.act('cancel')
                await client.wait(lambda g: g['interaction']['kind'] == 'priority' and g['interaction']['ready']
                                  and any(c['fid'] == card['fid'] for c in g['hand']))
            card = await client.ready_to_cast('Grizzly Bears', 2)
            await client.act('play', cardId=card['fid'])
            await client.wait(lambda g: any(c['fid'] == card['fid'] for p in g['players'] for c in p['battlefield']))
            print(json.dumps({'case': 'unaffordable-cancel-recast-resolve', 'result': 'PASS'}), flush=True)
        finally:
            client.reader.cancel()
            await asyncio.gather(client.reader, return_exceptions=True)


async def release_control_case(session, endpoint):
    async with session.ws_connect(endpoint) as socket:
        client = Client(socket)
        try:
            await socket.send_json({'id': 'newgame', 'deck': 'Deck\n32 Forest\n28 Grizzly Bears'})
            card = await client.ready_to_cast('Grizzly Bears', 2)
            await socket.send_json({'id': 'policy', 'control': 'temporary'})
            await client.wait(lambda g: g['interaction']['policy']['control'] == 'temporary')
            await client.act('play', cardId=card['fid'])
            payment = await client.wait(lambda g: g['interaction']['kind'] == 'payMana' and g['interaction']['ready'])
            await asyncio.sleep(.35)
            assert client.latest['interaction']['requestId'] == payment['interaction']['requestId']
            await client.act('pass')
            priority = await client.wait(lambda g: g['interaction']['kind'] == 'priority' and g['interaction']['ready'] and g['stack'])
            await asyncio.sleep(.35)
            assert client.latest['interaction']['requestId'] == priority['interaction']['requestId'], 'Full Control lost own-stack response'
            await socket.send_json({'id': 'policy', 'control': 'off'})
            await client.wait(lambda g: any(c['fid'] == card['fid'] for p in g['players'] for c in p['battlefield']))
            print(json.dumps({'case': 'full-control-own-stack-release', 'result': 'PASS'}), flush=True)
        finally:
            client.reader.cancel()
            await asyncio.gather(client.reader, return_exceptions=True)


async def response_case(session, endpoint):
    """Two real human controllers: a live response must survive default auto-pass."""
    async with session.ws_connect(endpoint) as first, session.ws_connect(endpoint) as second:
        clients = [Client(first), Client(second)]
        room = 'interaction-regression-' + uuid.uuid4().hex
        try:
            for index, socket in enumerate([first, second]):
                await socket.send_json({'id': 'joinbattle', 'room': room, 'uid': str(index), 'name': 'Test ' + str(index),
                                        'deck': 'Deck\n32 Mountain\n28 Lightning Bolt'})
            caster = responder = card = None
            for _ in range(400):
                current = next((c for c in clients if c.latest and c.latest.get('interaction', {}).get('ready')), None)
                if current is None:
                    await asyncio.sleep(.015)
                    continue
                game = current.latest
                req = game['interaction']
                if req['kind'] == 'priority' and game['turn'] == game['you'] and game['step'] in ('MAIN1', 'MAIN2'):
                    me = next(p for p in game['players'] if p['id'] == game['you'])
                    other = next(c for c in clients if c is not current)
                    opp = other.latest
                    available = set(req['playableCardIds'])
                    lands = [c for c in game['hand'] if 'Land' in c['types'] and c['fid'] in available]
                    if not any('Land' in c['types'] for c in me['battlefield']) and lands:
                        previous = req['requestId']
                        await current.act('play', cardId=lands[0]['fid'])
                        await current.wait(lambda g: g['interaction']['requestId'] != previous)
                        continue
                    if opp:
                        opp_player = next(p for p in opp['players'] if p['id'] == opp['you'])
                        mine_ready = any('Land' in c['types'] and not c['tapped'] for c in me['battlefield'])
                        theirs_ready = any('Land' in c['types'] and not c['tapped'] for c in opp_player['battlefield'])
                        bolts = [c for c in game['hand'] if c['name'] == 'Lightning Bolt' and c['fid'] in available]
                        if mine_ready and theirs_ready and bolts and any(c['name'] == 'Lightning Bolt' for c in opp['hand']):
                            caster, responder, card = current, other, bolts[0]
                            break
                await current.advance()
            assert caster, 'Did not prepare both players for a response'
            await caster.act('play', cardId=card['fid'])
            target = await caster.wait(lambda g: g['interaction']['kind'] == 'chooseTarget' and g['interaction']['ready'])
            await caster.act('selectPlayer', player=next(p['id'] for p in target['players'] if p['id'] != target['you']))
            response = await responder.wait(lambda g: g['interaction']['kind'] == 'priority' and g['interaction']['ready'] and g['stack'])
            response_card = next(c for c in response['hand'] if c['name'] == 'Lightning Bolt' and c['fid'] in response['interaction']['playableCardIds'])
            await asyncio.sleep(.4)
            assert responder.latest['interaction']['requestId'] == response['interaction']['requestId'], 'Available response was auto-passed'
            await responder.act('play', cardId=response_card['fid'])
            target = await responder.wait(lambda g: g['interaction']['kind'] == 'chooseTarget' and g['interaction']['ready'])
            await responder.act('selectPlayer', player=next(p['id'] for p in target['players'] if p['id'] != target['you']))
            result = await caster.wait(lambda g: all(p['life'] == 17 for p in g['players']) and not g['stack'])
            assert all(p['life'] == 17 for p in result['players'])
            print(json.dumps({'case': 'opponent-response-preserved-and-cast', 'result': 'PASS'}), flush=True)
        finally:
            await first.send_json({'id': 'surrender'})
            for client in clients:
                client.reader.cancel()
            await asyncio.gather(*(c.reader for c in clients), return_exceptions=True)


async def mulligan_case(session, endpoint):
    async with session.ws_connect(endpoint) as socket:
        client = Client(socket)
        try:
            await socket.send_json({'id': 'newgame', 'deck': 'Deck\n32 Forest\n28 Grizzly Bears'})
            for _ in range(15):
                game = await client.wait(lambda g: g.get('interaction', {}).get('ready'))
                if game['interaction']['kind'] == 'mulligan':
                    break
                await client.advance()
            else:
                raise AssertionError('Did not reach initial mulligan')
            first = game['interaction']['mulligan']['startingPlayer']
            for count in range(3):
                game = await client.wait(lambda g: g['interaction']['kind'] == 'mulligan' and g['interaction']['ready'])
                req = game['interaction']
                assert len(game['hand']) == 7, 'A redraw must display all seven cards'
                assert req['mulligan']['keepCount'] == 7 - count, req
                assert req['mulligan']['toBottom'] == count, req
                assert req['mulligan']['nextToBottom'] == count + 1, req
                if count == 2:
                    break
                history_start = len(client.history)
                packet = await client.act('cancel')
                await client.wait(lambda g: g['interaction']['kind'] == 'mulligan' and g['interaction']['ready']
                                  and g['interaction']['requestId'] != req['requestId'])
                assert not any(g['interaction']['kind'] == 'mulliganBottom'
                               for g in list(client.history)[history_start:]), 'Redraw requested redundant bottoming'
                assert (await client.packet(packet))['outcome'] == 'accepted'
            await client.act('pass')
            game = await client.wait(lambda g: g['interaction']['kind'] == 'mulliganBottom' and g['interaction']['ready'])
            assert game['interaction']['mulligan']['toBottom'] == 2
            assert len(game['hand']) == 7
            chosen = [c['fid'] for c in game['hand'][:2]]
            for fid in chosen:
                previous = client.latest['interaction']['requestId']
                await client.act('select', cardId=fid)
                await client.wait(lambda g: g['interaction']['requestId'] != previous and g['interaction']['ready'])
            assert set(client.latest['interaction']['selectedCardIds']) == set(chosen)
            assert client.latest['interaction']['canConfirm']
            await client.act('pass')
            game = await client.wait(lambda g: g['interaction']['kind'] == 'priority' and g['interaction']['ready'])
            assert not any(c['fid'] in chosen for c in game['hand'])
            # The starting player skips the first draw; the other player has drawn once.
            assert len(game['hand']) == (5 if first == game['you'] else 6), game['hand']
            print(json.dumps({'case': 'redraw-twice-without-bottoming-then-keep-five', 'result': 'PASS'}), flush=True)
        finally:
            client.reader.cancel()
            await asyncio.gather(client.reader, return_exceptions=True)


async def main():
    endpoint = sys.argv[1] if len(sys.argv) > 1 else 'ws://127.0.0.1:18999'
    if not endpoint.startswith(('ws://127.0.0.1:', 'ws://localhost:')):
        raise SystemExit('This regression script only permits a local test bridge')
    async with aiohttp.ClientSession() as session:
        for mode in ['automatic', 'manual', 'fullControl']:
            await run_case(session, endpoint, mode)
        await run_case(session, endpoint, 'automatic', 'Lightning Bolt', 'Mountain', 1)
        await unpaid_case(session, endpoint)
        await release_control_case(session, endpoint)
        await response_case(session, endpoint)
        await mulligan_case(session, endpoint)


if __name__ == '__main__':
    asyncio.run(main())
