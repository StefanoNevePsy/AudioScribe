/**
 * Impostazioni > Locale: scaricare, scegliere ed eliminare i modelli.
 * @format
 */
import React from 'react';
import { Alert, NativeModules, Text } from 'react-native';
import ReactTestRenderer, { act } from 'react-test-renderer';
import AsyncStorage from '@react-native-async-storage/async-storage';

const SIZES: Record<string, number> = {
  'parakeet-ultra-int8': 667_729_022,
  'cohere-nano-int8': 488_855_146,
  'cohere-2b-int8': 2_148_168_922,
};
const disk: Record<string, number> = {};
const LocalAsr = {
  addListener: jest.fn(),
  removeListeners: jest.fn(),
  cancelDownload: jest.fn(),
  warmUp: jest.fn(async () => true),
  getModels: jest.fn(async () => Object.keys(SIZES).map(id => ({
    id, installed: disk[id] === SIZES[id], downloading: false, downloadedBytes: disk[id] || 0, totalBytes: SIZES[id],
  }))),
  downloadModel: jest.fn(async (id: string) => { disk[id] = SIZES[id]; }),
  deleteModel: jest.fn(async (id: string) => { delete disk[id]; }),
};
NativeModules.LocalAsr = LocalAsr;
const App = require('../App').default;

let tree: ReactTestRenderer.ReactTestRenderer;
const flush = () => act(async () => { for (let i = 0; i < 20; i++) await Promise.resolve(); });
const texts = () => tree.root.findAllByType(Text).map(t => [t.props.children].flat(9).join(''));
const press = async (match: string, index = 0) => {
  const nodes = tree.root.findAll(n =>
    typeof n.props.onPress === 'function' && (n.props.label === match || n.props.accessibilityLabel === match), { deep: false });
  await act(async () => { nodes[index].props.onPress(); });
  await flush();
};
// Preme il pulsante di conferma (l'ultimo) dell'avviso piu recente.
const confirm = async () => {
  const calls = (Alert.alert as jest.Mock).mock.calls;
  await act(async () => { await calls[calls.length - 1][2].at(-1).onPress(); });
  await flush();
};

test('scarica, sceglie ed elimina i modelli locali', async () => {
  jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  await AsyncStorage.setItem('@provider', 'local');
  disk['parakeet-ultra-int8'] = SIZES['parakeet-ultra-int8']; // gia installato con la versione precedente
  await act(async () => { tree = ReactTestRenderer.create(<App />); });
  await flush();
  expect(LocalAsr.warmUp).not.toHaveBeenCalledWith('cohere-2b-int8');
  await press('Impostazioni');

  expect(texts()).toEqual(expect.arrayContaining(['Parakeet Ultra', 'Cohere Nano', 'Cohere 2B', 'In uso']));

  await press('Scarica · 2,15 GB');
  await confirm();
  expect(LocalAsr.downloadModel).toHaveBeenCalledWith('cohere-2b-int8');
  expect(await AsyncStorage.getItem('@local_model')).toBeNull(); // Parakeet resta quello in uso
  await press('Usa questo modello');
  expect(await AsyncStorage.getItem('@local_model')).toBe('cohere-2b-int8');
  expect(LocalAsr.warmUp).toHaveBeenLastCalledWith('cohere-2b-int8');
  expect(texts()).toContain('Ripulisci il parlato');

  // Eliminare quello in uso libera lo spazio e torna all'altro gia scaricato.
  await press('Elimina', 1);
  await confirm();
  expect(LocalAsr.deleteModel).toHaveBeenCalledWith('cohere-2b-int8');
  expect(await AsyncStorage.getItem('@local_model')).toBe('parakeet-ultra-int8');
  expect(texts()).toContain('Scarica · 2,15 GB');

  // Un download lasciato a meta si puo riprendere o eliminare.
  await press('Elimina');
  await confirm();
  disk['cohere-nano-int8'] = 200_000_000;
  await press('Scarica · 668 MB');
  await confirm();
  expect(texts()).toEqual(expect.arrayContaining(['A metà', '200 MB sul telefono']));
  await press('Elimina', 1);
  await confirm();
  expect(LocalAsr.deleteModel).toHaveBeenLastCalledWith('cohere-nano-int8');
  await act(async () => tree.unmount());
});
