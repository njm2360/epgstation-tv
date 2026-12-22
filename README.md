# epgstation-tv

[EPGStation](https://github.com/l3tnun/EPGStation) v2をFire TVのリモコンで操作するためのクライアントアプリです。家庭用レコーダーのような番組表と操作で、テレビの視聴、予約、録画の再生ができます。

| 録画再生 | テレビ視聴 |
| :-: | :-: |
| ![録画再生](https://github.com/user-attachments/assets/cdb424b8-b1a1-4e8f-81e2-175cc17c6ec5) | ![テレビ視聴](https://github.com/user-attachments/assets/dde8a6f1-988e-4240-8526-7b441f1d2622) |
| 番組表 | 番組内容 |
| ![番組表](https://github.com/user-attachments/assets/bc684b55-8d7a-401e-b62f-8f467af1dbd9) | ![番組内容](https://github.com/user-attachments/assets/fa9781b8-02bf-4b18-8690-1d8d89e05d7e) |
| 録画一覧 | 録画番組内容 |
| ![録画一覧](https://github.com/user-attachments/assets/315ec193-ce03-47ae-9bfd-d1ac9fc8a496) | ![録画番組内容](https://github.com/user-attachments/assets/ce508463-ff45-4cc8-8613-709494ab6a3e) |
| 予約一覧 | 時間指定予約 |
| ![予約一覧](https://github.com/user-attachments/assets/2a367b73-f145-4186-ad16-4e9e513a60f4) | ![時間指定予約](https://github.com/user-attachments/assets/da2b720f-7bb1-4b85-9daa-98c298b65840) |

## 機能

- リモコンで操作するレコーダー風の番組表（表示チャンネル数の切り替え、ジャンル別の色分け、チャンネル別表示）
- 番組表からのワンタッチ予約・毎週予約
- 日時と放送局を指定する時間指定予約（番組予約の詳細設定から登録）
- 毎週予約を1行にまとめた予約一覧
- 毎週予約のシリーズ終了のお知らせ
- 重複した予約の一覧と、取り消して空いたときの再予約
- シリーズをまとめた録画一覧と、次の回の自動再生
- 録画できる残り時間の表示
- 録画TSをそのまま再生、続きから再生、段階的な早送り・早戻し
- 録画中の番組の追っかけ再生
- 音声付きの再生速度の変更（0.8～1.6倍、再生中のサブメニューで選択）
- 主音声・副音声の切り替え（再生中・視聴中のサブメニューで選択）
- 字幕の表示（再生中・視聴中のサブメニューで入・切）
- データ放送の表示（視聴中のサブメニューから、dボタン・青・赤・緑・黄・数字を入力）
- 放送中の番組の視聴（上下キーで選局、決定キーで放送中の番組の一覧、サブメニューから番組内容・3桁入力選局・サブチャンネル選局）

### 制限事項

- 視聴と番組表は地上波のみ（BS/CSは非対応）
- データ放送は視聴中のみ（録画の再生中は非対応）
- 番組検索、キーワード予約の作成は非対応
- デュアルモノ（1本の音声に主音声と副音声が入る方式）の切り替えは非対応
- 未視聴の印と続きの位置はFire TV本体に保存（ほかの端末とは共有しない）

キーワード予約はEPGStationのWeb画面で作成してください。予約一覧に「おまかせ予約」として表示されます。

## 動作環境

EPGStation v2と、Fire OS 7（Android 9）以降のFire TVで動作します。
動作を確認したのはFire TV Stick 4K Max（第2世代）のみです。

EPGStationの設定 `needToReplaceEnclosingCharacters` は既定の `true` のままにしてください。アプリは「[字]」のように置き換えられた記号を囲み文字で表示します。`false` の場合は、番組名の記号が絵文字で表示されます。

テレビの視聴には、EPGStationの設定 `stream.live.ts.m2ts` に無変換（`cmd` の無い項目）が必要です。視聴はEPGStationのチューナーを1つ使います。視聴中に録画が始まってチューナーが足りなくなると、録画する放送局に切り替わります。

録画と放送のTSはサーバーでエンコードせずにそのまま再生するので、Fire TVにMPEG-2のハードウェアデコーダが必要です。

<!--  ToDo 機種一覧と動作確認した表を作りたい -->

## インストール

[Releases](../../releases)からAPKをダウンロードします。

PCには[Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)のadbを入れておきます。

Fire TVの開発者オプションでADBデバッグを有効にします。開発者オプションが表示されていない場合は、「設定 → マイFire TV → バージョン情報」でデバイス名を7回押すと出てきます。IPアドレスは「設定 → マイFire TV → バージョン情報 → ネットワーク」で確認してください。

PCで次のコマンドを実行します。初めて接続したときはUSBデバッグの許可を求める画面が出るので、許可してください。

```sh
adb connect <Fire TVのIPアドレス>:5555
adb install epgstation-tv-<バージョン>.apk
```

## 更新

新しいバージョンがあると、アプリの起動時にお知らせが出ます。「更新」を選ぶと、ダウンロードしてインストールします。設定は残ります。

初めて更新するときは、アプリが「設定 → マイFire TV → 開発者オプション → 未知のアプリをインストール」を開きます。一覧のEPGStation TVをオンにして、戻るキーでアプリに戻ると、インストールの確認画面が出ます。

アプリ内の更新と `adb install -r` による更新では、ホーム画面のアイコンが空白になります。アプリは起動できます。原因は調査中で、今後直す予定です。アイコンを表示したい場合は、`-k` を付けてアンインストールしてからインストールします。`-k` を付けると、設定は残ります。

```sh
adb shell pm uninstall -k com.njm2360.epgstationtv
adb install epgstation-tv-<バージョン>.apk
```

## 設定

設定画面は、ホームでメニューキーを押すと開きます。サーバーURLを設定するまでは、ホームでどの項目を選んでも「接続設定」が開きます。

| 項目 | 内容 |
| --- | --- |
| 更新の通知 | 「入」の場合、起動時にGitHubのReleasesで新しいバージョンを確認して知らせます |
| 時計表示 | 「入」の場合、録画の再生中とテレビの視聴中に、画面の左下に時刻を表示します |
| 郵便番号 | データ放送の天気など、地域の情報に使います |
| 接続設定 → サーバーURL | EPGStationのURLを `http://192.168.1.10:8888` や `https://epgstation.example.com` の形式で入力します |
| 接続設定 → CA証明書 | プライベートCAの証明書を使うサーバーの場合に、CA証明書ファイルを置いたhttpのURLを入力します。アプリはそのCAをインポートして信頼します。インポート済みの場合は、別の証明書のインポートか削除を選びます |

## ビルド

JDK 21とAndroid SDKを用意してください。

```sh
./gradlew assembleDebug
```

ビルドしたAPKをインストールする場合は、APKのファイル名を `app/build/outputs/apk/debug/app-debug.apk` に読み替えてください。

データ放送の画面（`app/src/main/assets/bml/main.js`）は、[web-bml](https://github.com/tsukumijima/web-bml)を使う `bml/main.ts` から生成したものです。`bml/main.ts` を変更した場合は、Node.jsを用意して生成し直してください。

```sh
cd bml
npm ci
npm run build
```

ReleasesのAPKとビルドしたAPKは署名が異なります。一方からもう一方へ入れ替える場合は、`-k` を付けずにアンインストールしてください。設定は入力し直しになります。
